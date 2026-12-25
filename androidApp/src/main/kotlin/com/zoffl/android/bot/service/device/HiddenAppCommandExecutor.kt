package com.zoffl.android.bot.service.device

import android.content.Context
import android.content.Intent
import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.gateway.device.HiddenDisplayController
import com.zoffl.android.bot.gateway.device.HiddenDisplayGeometry
import com.zoffl.android.bot.gateway.device.HiddenInputAction
import com.zoffl.android.bot.gateway.device.HiddenInputController
import com.zoffl.android.bot.gateway.device.HiddenIntents
import com.zoffl.android.bot.gateway.device.HiddenTasks
import com.zoffl.android.bot.gateway.device.InstalledApp
import com.zoffl.android.bot.gateway.device.InstalledApps
import com.zoffl.android.bot.gateway.device.IntentExtraValue
import com.zoffl.android.bot.gateway.device.IntentLaunchSpec
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.handleFailure
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

private val ERROR_CODE_PATTERN = Regex("[a-z_]+")

fun nativeHiddenDeviceFailure(error: Throwable, fallback: String): DeviceError {
    val cause = unwrapInvocationTarget(error)
    val message = failureMessageOf(cause)
    val code = failureCodeOf(message, fallback)
    return DeviceError(code, message)
}

private fun unwrapInvocationTarget(error: Throwable): Throwable {
    var cause = error
    while (true) {
        cause = nextInvocationCause(cause) ?: return cause
    }
}

private fun nextInvocationCause(error: Throwable): Throwable? =
    if (error is InvocationTargetException) error.cause else null

private fun failureMessageOf(cause: Throwable): String =
    cause.message ?: cause.toString()

private fun failureCodeOf(message: String, fallback: String): String =
    if (message.matches(ERROR_CODE_PATTERN)) message else fallback

class HiddenAppCommandExecutor(
    private val context: Context,
    private val tasks: HiddenTasks,
    private val displays: HiddenDisplayController,
    private val input: HiddenInputController,
    private val installedApps: InstalledApps,
    private val owners: ConcurrentHashMap<String, DisplayPolicy>,
) {
    private val displayPolicies: Map<String, DisplayPolicy> = buildDisplayPolicyMap()
    private val typedIntentExtraParsers: Map<Class<*>, (Any) -> IntentExtraValue> = mapOf(
        String::class.java to { IntentExtraValue.Text(it as String) },
        Boolean::class.javaObjectType to { IntentExtraValue.Flag(it as Boolean) },
        Int::class.javaObjectType to { IntentExtraValue.IntValue(it as Int) },
        Long::class.javaObjectType to { IntentExtraValue.LongValue(it as Long) },
    )
    private val inputActionParsers: Map<String, (JSONObject?) -> Result<HiddenInputAction, DeviceError>> = mapOf(
        "tap" to ::parseSwipeAction,
        "long-press" to ::parseSwipeAction,
        "swipe" to ::parseSwipeAction,
        "press" to ::parsePressAction,
        "type" to ::parseTypeAction,
        "editor-action" to ::parseEditorAction,
    )

    suspend fun commandReply(request: JSONObject, operation: String): JSONObject {
        val errorCode = if (operation == "launch") "hidden_launch_failed" else "adb_failed"
        val result = try {
            execute(request)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.Failure(nativeHiddenDeviceFailure(error, errorCode))
        } catch (error: LinkageError) {
            Result.Failure(nativeHiddenDeviceFailure(error, errorCode))
        }
        return when (result) {
            is Result.Success -> JSONObject().put("ok", true).put("result", result.value)
            is Result.Failure -> JSONObject().put("ok", false).put("error", JSONObject().put("code", result.error.code).put("message", result.error.message))
        }
    }

    private suspend fun execute(request: JSONObject): Result<JSONObject, DeviceError> {
        val operation = request.getString("operation")
        if (operation == "ping") return Result.Success(JSONObject())
        val owner = request.optString("owner")
        if (owner.isEmpty() || owner.length > 128) return Result.Failure(DeviceError("adb_failed", "Invalid hidden owner."))
        return executeForOwner(operation, owner, request.optJSONObject("args"))
    }

    private suspend fun executeForOwner(
        operation: String,
        owner: String,
        args: JSONObject?,
    ): Result<JSONObject, DeviceError> = when (operation) {
        "clear" -> {
            displays.releaseOwner(owner)
            Result.Success(JSONObject())
        }
        "bind-owner" -> bindOwner(owner, args)
        else -> executeRegisteredOwner(operation, owner, args)
    }

    private fun bindOwner(owner: String, args: JSONObject?): Result<JSONObject, DeviceError> {
        val policy = findDisplayPolicy(args)
            ?: return Result.Failure(DeviceError("adb_failed", "Invalid display policy."))
        return registerOwnerPolicy(owner, policy)
    }

    private fun registerOwnerPolicy(owner: String, policy: DisplayPolicy): Result<JSONObject, DeviceError> {
        val existing = owners.putIfAbsent(owner, policy)
        return if (existing == null) Result.Success(JSONObject()) else confirmOwnerPolicy(existing, policy)
    }

    private fun confirmOwnerPolicy(existing: DisplayPolicy, policy: DisplayPolicy): Result<JSONObject, DeviceError> =
        if (existing == policy) {
            Result.Success(JSONObject())
        } else {
            Result.Failure(DeviceError("policy_denied", "Owner policy cannot change."))
        }

    private fun buildDisplayPolicyMap(): Map<String, DisplayPolicy> {
        val map = HashMap<String, DisplayPolicy>()
        for (entry in DisplayPolicy.entries) {
            map[entry.name] = entry
        }
        return map
    }

    private fun findDisplayPolicy(args: JSONObject?): DisplayPolicy? {
        if (args == null) return null
        return displayPolicies[args.optString("policy")]
    }

    private suspend fun executeRegisteredOwner(
        operation: String,
        owner: String,
        args: JSONObject?,
    ): Result<JSONObject, DeviceError> {
        val policy = owners[owner] ?: return Result.Failure(DeviceError("invalid_owner", "Owner is not registered."))
        if (operation == "apps") return queryInstalledApps(args)
        return executeControlledOperation(operation, owner, policy, args)
    }

    private suspend fun executeControlledOperation(
        operation: String,
        owner: String,
        policy: DisplayPolicy,
        args: JSONObject?,
    ): Result<JSONObject, DeviceError> {
        val strict = policy == DisplayPolicy.VirtualOnly
        if (strict && isBlockedInVirtualOnly(operation, args)) {
            return Result.Failure(DeviceError("policy_denied", "Only virtual app actions are available."))
        }
        return executePolicyCheckedOperation(operation, owner, strict, args)
    }

    private fun isBlockedInVirtualOnly(operation: String, args: JSONObject?): Boolean =
        operation == "visible-launch" || isNonBackPress(operation, args)

    private fun isNonBackPress(operation: String, args: JSONObject?): Boolean =
        if (operation == "press") isNonBackAction(args) else false

    private fun isNonBackAction(args: JSONObject?): Boolean =
        optStringArg(args, "action") != "back"

    private suspend fun executePolicyCheckedOperation(
        operation: String,
        owner: String,
        strict: Boolean,
        args: JSONObject?,
    ): Result<JSONObject, DeviceError> =
        if (operation == "launch") {
            executeHiddenLaunch(owner, args)
        } else {
            executeNonHiddenLaunch(operation, owner, strict, args)
        }

    private suspend fun executeNonHiddenLaunch(
        operation: String,
        owner: String,
        strict: Boolean,
        args: JSONObject?,
    ): Result<JSONObject, DeviceError> =
        if (operation == "visible-launch") {
            executeVisibleLaunch(owner, args)
        } else {
            executeDisplayOrInput(operation, owner, strict, args)
        }

    private suspend fun queryInstalledApps(args: JSONObject?): Result<JSONObject, DeviceError> {
        val apps = installedApps.query(optStringArg(args, "query")).getOrElse { return Result.Failure(it) }
        val arr = JSONArray()
        for (app in apps) {
            arr.put(encodeInstalledApp(app))
        }
        return Result.Success(JSONObject().put("apps", arr))
    }

    private fun encodeInstalledApp(app: InstalledApp): JSONObject {
        val launchers = JSONArray()
        for (launcher in app.launchers) {
            launchers.put(JSONObject().put("name", launcher.name).put("component", launcher.component))
        }
        return JSONObject().put("name", app.name).put("package", app.packageName).put("launchers", launchers)
    }

    private fun optStringArg(args: JSONObject?, key: String): String =
        if (args == null) "" else stringOrEmpty(args.optString(key))

    private fun stringOrEmpty(value: String?): String = if (value == null) "" else value

    private suspend fun executeHiddenLaunch(owner: String, args: JSONObject?): Result<JSONObject, DeviceError> {
        val spec = parseIntentSpec(args ?: JSONObject()).getOrElse { return Result.Failure(it) }
        return launchHiddenSpec(owner, spec)
    }

    private suspend fun launchHiddenSpec(owner: String, spec: IntentLaunchSpec): Result<JSONObject, DeviceError> {
        val launch = displays.launchChecked(owner, spec).getOrElse { return Result.Failure(it) }
        return Result.Success(
            JSONObject()
                .put("displayId", launch.geometry.displayId)
                .put("taskId", launch.taskId)
                .put("screenWidth", launch.geometry.screenWidth)
                .put("screenHeight", launch.geometry.screenHeight)
                .put("rotation", launch.geometry.rotation)
                .put("hidden", launch.hidden)
                .put("generation", launch.generation),
        )
    }

    private suspend fun executeVisibleLaunch(owner: String, args: JSONObject?): Result<JSONObject, DeviceError> {
        val spec = parseIntentSpec(args ?: JSONObject()).getOrElse { return Result.Failure(it.copy(code = "intent_failed")) }
        return startVisibleSpec(owner, spec)
    }

    private suspend fun startVisibleSpec(owner: String, spec: IntentLaunchSpec): Result<JSONObject, DeviceError> {
        val launch = HiddenIntents.build(context, spec).getOrElse { return Result.Failure(it.copy(code = "intent_failed")) }
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        tasks.startVisibleActivity(launch).handleFailure { return Result.Failure(it) }
        displays.releaseOwner(owner)
        return Result.Success(JSONObject().put("performed", true))
    }

    private suspend fun executeDisplayOrInput(
        operation: String,
        owner: String,
        strict: Boolean,
        args: JSONObject?,
    ): Result<JSONObject, DeviceError> {
        val expectedGen = expectedGeneration(args)
        return if (operation == "display") {
            executeDisplayDescribe(owner, expectedGen, strict)
        } else {
            executeCaptureOrInput(operation, owner, expectedGen, strict, args)
        }
    }

    private suspend fun executeCaptureOrInput(
        operation: String,
        owner: String,
        expectedGen: Long?,
        strict: Boolean,
        args: JSONObject?,
    ): Result<JSONObject, DeviceError> =
        if (operation == "capture") {
            executeDisplayCapture(owner, expectedGen, strict)
        } else {
            executeInputOperation(operation, owner, expectedGen, strict, args)
        }

    private fun expectedGeneration(args: JSONObject?): Long? =
        if (args == null) null else readExpectedGeneration(args)

    private fun readExpectedGeneration(args: JSONObject): Long? =
        if (args.has("targetGeneration")) args.getLong("targetGeneration") else null

    private fun expectedGeometry(args: JSONObject?): HiddenDisplayGeometry? =
        if (args == null) null else readExpectedGeometry(args)

    private fun readExpectedGeometry(args: JSONObject): HiddenDisplayGeometry? =
        if (args.has("screenWidth")) {
            HiddenDisplayGeometry(0, args.getInt("rotation"), args.getInt("screenWidth"), args.getInt("screenHeight"))
        } else {
            null
        }

    private suspend fun executeDisplayDescribe(
        owner: String,
        expectedGen: Long?,
        strict: Boolean,
    ): Result<JSONObject, DeviceError> {
        val desc = displays.describeOwner(owner, expectedGen, strict).getOrElse { return Result.Failure(it) }
        val payload = JSONObject()
            .put("displayId", desc.geometry.displayId)
            .put("screenWidth", desc.geometry.screenWidth)
            .put("screenHeight", desc.geometry.screenHeight)
            .put("rotation", desc.geometry.rotation)
        putOptionalTaskId(payload, desc.taskId)
        return Result.Success(payload)
    }

    private fun putOptionalTaskId(payload: JSONObject, taskId: Int?) {
        if (taskId != null) payload.put("taskId", taskId)
    }

    private suspend fun executeDisplayCapture(
        owner: String,
        expectedGen: Long?,
        strict: Boolean,
    ): Result<JSONObject, DeviceError> {
        val cap = displays.capture(owner, expectedGen, strict).getOrElse { return Result.Failure(it) }
        return Result.Success(
            JSONObject()
                .put("displayId", cap.geometry.displayId)
                .put("screenWidth", cap.geometry.screenWidth)
                .put("screenHeight", cap.geometry.screenHeight)
                .put("rotation", cap.geometry.rotation)
                .put("width", cap.width)
                .put("height", cap.height)
                .put("png", cap.pngBase64),
        )
    }

    private suspend fun executeInputOperation(
        operation: String,
        owner: String,
        expectedGen: Long?,
        strict: Boolean,
        args: JSONObject?,
    ): Result<JSONObject, DeviceError> {
        val expectedGeom = expectedGeometry(args)
        val action = parseInputAction(operation, args).getOrElse { return Result.Failure(it) }
        input.perform(owner, expectedGen, strict, expectedGeom, action).handleFailure { return Result.Failure(it) }
        return Result.Success(JSONObject().put("performed", true))
    }

    private fun parseInputAction(operation: String, args: JSONObject?): Result<HiddenInputAction, DeviceError> {
        val parser = inputActionParsers[operation]
            ?: return Result.Failure(DeviceError("invalid_arguments", "Unsupported operation."))
        return parser(args)
    }

    private fun parseSwipeAction(args: JSONObject?): Result<HiddenInputAction, DeviceError> {
        val a = args ?: return Result.Failure(DeviceError("invalid_arguments", "Missing gesture arguments."))
        return Result.Success(
            HiddenInputAction.Swipe(
                a.getDouble("x").toFloat(),
                a.getDouble("y").toFloat(),
                a.getDouble("x2").toFloat(),
                a.getDouble("y2").toFloat(),
                a.getInt("durationMs"),
            ),
        )
    }

    private fun parsePressAction(args: JSONObject?): Result<HiddenInputAction, DeviceError> =
        Result.Success(HiddenInputAction.Press(optStringArg(args, "action")))

    private fun parseTypeAction(args: JSONObject?): Result<HiddenInputAction, DeviceError> {
        val a = args ?: return Result.Failure(DeviceError("invalid_arguments", "Missing type arguments."))
        return Result.Success(
            HiddenInputAction.TypeText(
                a.getString("inputOwner"),
                a.getString("inputLease"),
                a.getLong("inputDeadline"),
                a.getString("value"),
            ),
        )
    }

    private fun parseEditorAction(args: JSONObject?): Result<HiddenInputAction, DeviceError> {
        val a = args ?: return Result.Failure(DeviceError("invalid_arguments", "Missing editor-action arguments."))
        return Result.Success(
            HiddenInputAction.EditorAction(
                a.getString("inputOwner"),
                a.getString("inputLease"),
                a.getLong("inputDeadline"),
            ),
        )
    }

    private fun parseIntentSpec(args: JSONObject): Result<IntentLaunchSpec, DeviceError> =
        captureResult({ DeviceError("invalid_arguments", it.message ?: "Invalid intent arguments.") }) {
            IntentLaunchSpec(
                uri = optPresentString(args, "uri"),
                action = optPresentString(args, "action"),
                data = optPresentString(args, "data"),
                type = optPresentString(args, "type"),
                packageName = optPresentString(args, "package"),
                component = optPresentString(args, "component"),
                categories = parseIntentCategories(args.optJSONArray("categories")),
                extras = parseIntentExtras(args.optJSONObject("extras")),
            )
        }

    private fun optPresentString(args: JSONObject, key: String): String? =
        if (args.has(key) && !args.isNull(key)) args.optString(key) else null

    private fun parseIntentCategories(array: JSONArray?): List<String> =
        if (array == null) emptyList() else readIntentCategories(array)

    private fun readIntentCategories(array: JSONArray): List<String> =
        List(array.length()) { array.getString(it) }

    private fun parseIntentExtras(obj: JSONObject?): Map<String, IntentExtraValue> =
        if (obj == null) emptyMap() else readIntentExtras(obj)

    private fun readIntentExtras(obj: JSONObject): Map<String, IntentExtraValue> {
        val result = LinkedHashMap<String, IntentExtraValue>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            result[key] = parseIntentExtraValue(obj.get(key))
        }
        return result
    }

    private fun parseIntentExtraValue(value: Any): IntentExtraValue =
        if (value == JSONObject.NULL) IntentExtraValue.NullValue else parseNonNullExtraValue(value)

    private fun parseNonNullExtraValue(value: Any): IntentExtraValue {
        val parser = typedIntentExtraParsers[value.javaClass]
        return if (parser != null) parser(value) else parseNumericOrFallbackExtraValue(value)
    }

    private fun parseNumericOrFallbackExtraValue(value: Any): IntentExtraValue =
        if (value is Number) IntentExtraValue.DoubleValue(value.toDouble()) else IntentExtraValue.Text(value.toString())
}
