package com.zoffl.android.bot.gateway.device

import com.zoffl.android.bot.gateway.settings.CredentialKind
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import java.lang.reflect.InvocationTargetException
import kotlin.coroutines.cancellation.CancellationException
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

private val ERROR_CODE_PATTERN = Regex("[a-z_]+")
private val SWIPE_OPERATIONS = setOf("tap", "long-press", "swipe")

sealed interface HiddenProtocolRequest {
    data class Shutdown(val id: String) : HiddenProtocolRequest
    data class Cancel(val id: String) : HiddenProtocolRequest
    data class Preview(val id: String, val enabled: Boolean) : HiddenProtocolRequest
    data class VirtualScreenPolicy(val id: String, val alwaysOn: Boolean) : HiddenProtocolRequest

    class UnlockScreen(
        val id: String,
        val owner: String,
        val kind: CredentialKind?,
        val secret: CharArray?,
    ) : HiddenProtocolRequest

    data class Command(
        val id: String,
        val owner: String,
        val action: HiddenCommandAction,
    ) : HiddenProtocolRequest
}

data class HiddenInputLease(
    val inputOwner: String,
    val inputLease: String,
    val inputDeadline: Long,
)

sealed interface HiddenCommandAction {
    data object Ping : HiddenCommandAction
    data object ReleaseOwner : HiddenCommandAction
    data class BindOwner(val policy: DisplayPolicy?) : HiddenCommandAction
    data class QueryApps(val query: String) : HiddenCommandAction
    data class HiddenLaunch(val spec: Result<IntentLaunchSpec, DeviceError>) : HiddenCommandAction
    data class VisibleLaunch(val spec: Result<IntentLaunchSpec, DeviceError>) : HiddenCommandAction
    data class DescribeDisplay(val expectedGeneration: Long?) : HiddenCommandAction
    data class CaptureDisplay(val expectedGeneration: Long?) : HiddenCommandAction
    data class Swipe(
        val expectedGeneration: Long?,
        val expectedGeometry: HiddenDisplayGeometry?,
        val x: Float,
        val y: Float,
        val x2: Float,
        val y2: Float,
        val durationMs: Int,
    ) : HiddenCommandAction

    data class Press(
        val expectedGeneration: Long?,
        val expectedGeometry: HiddenDisplayGeometry?,
        val action: String,
    ) : HiddenCommandAction

    data class TypeText(
        val expectedGeneration: Long?,
        val expectedGeometry: HiddenDisplayGeometry?,
        val lease: HiddenInputLease,
        val text: String,
    ) : HiddenCommandAction

    data class EditorAction(
        val expectedGeneration: Long?,
        val expectedGeometry: HiddenDisplayGeometry?,
        val lease: HiddenInputLease,
    ) : HiddenCommandAction

    data class Invalid(val error: DeviceError) : HiddenCommandAction
}

sealed interface HiddenProtocolReply {
    data class SuccessEmpty(val id: String) : HiddenProtocolReply
    data class Performed(val id: String) : HiddenProtocolReply
    data class Unlocked(val id: String) : HiddenProtocolReply
    data class Apps(val id: String, val apps: List<InstalledApp>) : HiddenProtocolReply
    data class Launch(val id: String, val launch: HiddenDisplayLaunch) : HiddenProtocolReply
    data class Display(val id: String, val description: HiddenDisplayDescription) : HiddenProtocolReply
    data class Capture(val id: String, val capture: HiddenCaptureResult) : HiddenProtocolReply
    data class Failure(
        val id: String,
        val error: DeviceError,
        val stage: String? = null,
    ) : HiddenProtocolReply
}

sealed interface HiddenProtocolEvent {
    data class Failed(val message: String) : HiddenProtocolEvent
    data class Takeover(val owner: String, val generation: Long) : HiddenProtocolEvent
    data object PreviewInactive : HiddenProtocolEvent
    data class PreviewActive(val width: Int, val height: Int) : HiddenProtocolEvent
}

fun deviceErrorFromThrowable(error: Throwable, fallbackCode: String): DeviceError {
    val cause = unwrapInvocationTarget(error)
    val message = cause.message ?: cause.toString()
    return DeviceError(errorCodeFor(message, fallbackCode), message)
}

fun errorCodeFor(message: String, fallbackCode: String): String =
    if (message.matches(ERROR_CODE_PATTERN)) message else fallbackCode

fun unwrapInvocationTarget(error: Throwable): Throwable {
    var cause = error
    while (cause is InvocationTargetException) {
        cause = cause.cause ?: return cause
    }
    return cause
}

fun parseProtocolRequest(source: String): HiddenProtocolRequest? {
    val json = parseJsonObject(source) ?: return null
    val id = json.opt("id") as? String ?: return null
    val operation = json.optString("operation")
    return parseOperationRequest(id, operation, json)
}

private fun parseJsonObject(source: String): JSONObject? = try {
    JSONObject(source)
} catch (_: JSONException) {
    null
}

private fun parseOperationRequest(id: String, operation: String, json: JSONObject): HiddenProtocolRequest = when (operation) {
    "shutdown" -> HiddenProtocolRequest.Shutdown(id)
    "cancel" -> HiddenProtocolRequest.Cancel(id)
    "preview" -> HiddenProtocolRequest.Preview(id, optBooleanArg(json, "enabled"))
    "virtual-screen-policy" -> HiddenProtocolRequest.VirtualScreenPolicy(id, optBooleanArg(json, "alwaysOn"))
    "unlock-screen" -> parseUnlockScreenRequest(id, json)
    else -> HiddenProtocolRequest.Command(id, json.optString("owner"), parseCommandAction(operation, json.optJSONObject("args")))
}

private fun parseUnlockScreenRequest(id: String, json: JSONObject): HiddenProtocolRequest.UnlockScreen {
    val owner = json.optString("owner")
    val arguments = removeJsonObject(json, "args")
    return HiddenProtocolRequest.UnlockScreen(id, owner, extractCredentialKind(arguments), extractSecretChars(arguments))
}

private fun removeJsonObject(json: JSONObject, key: String): JSONObject? =
    json.remove(key) as? JSONObject

private fun extractCredentialKind(arguments: JSONObject?): CredentialKind? =
    parseCredentialKind(arguments?.opt("kind"))

private fun extractSecretChars(arguments: JSONObject?): CharArray? =
    extractSecretString(arguments)?.toCharArray()

private fun extractSecretString(arguments: JSONObject?): String? =
    removeOptionalField(arguments, "secret") as? String

private fun removeOptionalField(arguments: JSONObject?, key: String): Any? =
    arguments?.remove(key)

private fun parseCredentialKind(rawKind: Any?): CredentialKind? =
    CredentialKind.entries.firstOrNull { it.name == rawKind }

private fun optBooleanArg(json: JSONObject, key: String): Boolean {
    val args = json.optJSONObject("args") ?: return false
    return args.optBoolean(key, false)
}

private fun parseCommandAction(operation: String, args: JSONObject?): HiddenCommandAction =
    parseOwnerOrAppAction(operation, args)
        ?: parseDisplayOrLaunchAction(operation, args)
        ?: parseGestureOrInputAction(operation, args)
        ?: HiddenCommandAction.Invalid(DeviceError("invalid_arguments", "Unsupported operation."))

private fun parseOwnerOrAppAction(operation: String, args: JSONObject?): HiddenCommandAction? = when (operation) {
    "ping" -> HiddenCommandAction.Ping
    "clear" -> HiddenCommandAction.ReleaseOwner
    "bind-owner" -> HiddenCommandAction.BindOwner(parseDisplayPolicy(args))
    "apps" -> HiddenCommandAction.QueryApps(optStringArg(args, "query"))
    else -> null
}

private fun parseDisplayOrLaunchAction(operation: String, args: JSONObject?): HiddenCommandAction? = when (operation) {
    "launch" -> HiddenCommandAction.HiddenLaunch(parseOptionalIntentSpec(args))
    "visible-launch" -> HiddenCommandAction.VisibleLaunch(parseOptionalIntentSpec(args))
    "display" -> parseDisplayAction(args)
    "capture" -> parseCaptureAction(args)
    else -> null
}

private fun parseGestureOrInputAction(operation: String, args: JSONObject?): HiddenCommandAction? = when (operation) {
    in SWIPE_OPERATIONS -> parseSwipeAction(args)
    "press" -> parsePressAction(args)
    "type" -> parseTypeTextAction(args)
    "editor-action" -> parseEditorAction(args)
    else -> null
}

private fun parseOptionalIntentSpec(args: JSONObject?): Result<IntentLaunchSpec, DeviceError> =
    parseIntentSpec(args ?: JSONObject())

private fun parseDisplayAction(args: JSONObject?): HiddenCommandAction =
    parseOptionalArgs(args, "Invalid target generation.") {
        HiddenCommandAction.DescribeDisplay(readOptionalGeneration(it))
    }

private fun parseCaptureAction(args: JSONObject?): HiddenCommandAction =
    parseOptionalArgs(args, "Invalid target generation.") {
        HiddenCommandAction.CaptureDisplay(readOptionalGeneration(it))
    }

private fun parsePressAction(args: JSONObject?): HiddenCommandAction =
    parseOptionalArgs(args, "Invalid press arguments.", ::buildPressAction)

private fun buildPressAction(args: JSONObject?): HiddenCommandAction =
    if (args == null) {
        HiddenCommandAction.Press(null, null, "")
    } else {
        HiddenCommandAction.Press(
            expectedGeneration = readExpectedGeneration(args),
            expectedGeometry = readExpectedGeometry(args),
            action = args.optString("action"),
        )
    }

private fun readOptionalGeneration(args: JSONObject?): Long? =
    args?.let(::readExpectedGeneration)

private fun parseDisplayPolicy(args: JSONObject?): DisplayPolicy? =
    DisplayPolicy.entries.firstOrNull { it.name == args?.optString("policy") }

private fun optStringArg(args: JSONObject?, key: String): String =
    args?.optString(key).orEmpty()

private fun parseSwipeAction(args: JSONObject?): HiddenCommandAction =
    parseRequiredArgs(args, "Missing gesture arguments.", "Invalid gesture arguments.") {
        HiddenCommandAction.Swipe(
            expectedGeneration = readExpectedGeneration(it),
            expectedGeometry = readExpectedGeometry(it),
            x = it.getDouble("x").toFloat(),
            y = it.getDouble("y").toFloat(),
            x2 = it.getDouble("x2").toFloat(),
            y2 = it.getDouble("y2").toFloat(),
            durationMs = it.getInt("durationMs"),
        )
    }

private fun parseTypeTextAction(args: JSONObject?): HiddenCommandAction =
    parseRequiredArgs(args, "Missing type arguments.", "Invalid type arguments.") {
        HiddenCommandAction.TypeText(
            expectedGeneration = readExpectedGeneration(it),
            expectedGeometry = readExpectedGeometry(it),
            lease = readInputLease(it),
            text = it.getString("value"),
        )
    }

private fun parseEditorAction(args: JSONObject?): HiddenCommandAction =
    parseRequiredArgs(args, "Missing editor-action arguments.", "Invalid editor-action arguments.") {
        HiddenCommandAction.EditorAction(
            expectedGeneration = readExpectedGeneration(it),
            expectedGeometry = readExpectedGeometry(it),
            lease = readInputLease(it),
        )
    }

private fun readInputLease(args: JSONObject): HiddenInputLease = HiddenInputLease(
    inputOwner = args.getString("inputOwner"),
    inputLease = args.getString("inputLease"),
    inputDeadline = args.getLong("inputDeadline"),
)

private fun parseRequiredArgs(
    args: JSONObject?,
    missingMessage: String,
    invalidMessage: String,
    parse: (JSONObject) -> HiddenCommandAction,
): HiddenCommandAction {
    if (args == null) return HiddenCommandAction.Invalid(DeviceError("invalid_arguments", missingMessage))
    return parseOptionalArgs(args, invalidMessage) { parse(args) }
}

private fun parseOptionalArgs(
    args: JSONObject?,
    invalidMessage: String,
    parse: (JSONObject?) -> HiddenCommandAction,
): HiddenCommandAction = try {
    parse(args)
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (error: Exception) {
    HiddenCommandAction.Invalid(DeviceError("adb_failed", errorMessage(error, invalidMessage)))
}

private fun errorMessage(error: Exception, fallback: String): String =
    error.message ?: fallback

private fun readExpectedGeneration(args: JSONObject): Long? =
    if (args.has("targetGeneration")) args.getLong("targetGeneration") else null

private fun readExpectedGeometry(args: JSONObject): HiddenDisplayGeometry? =
    if (args.has("screenWidth")) {
        HiddenDisplayGeometry(0, args.getInt("rotation"), args.getInt("screenWidth"), args.getInt("screenHeight"))
    } else {
        null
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
    if (array == null) emptyList() else List(array.length()) { array.getString(it) }

private fun parseIntentExtras(obj: JSONObject?): Map<String, IntentExtraValue> {
    if (obj == null) return emptyMap()
    val result = LinkedHashMap<String, IntentExtraValue>()
    val keys = obj.keys()
    while (keys.hasNext()) {
        val key = keys.next()
        result[key] = parseIntentExtraValue(obj.get(key))
    }
    return result
}

private fun parseIntentExtraValue(value: Any): IntentExtraValue = when (value) {
    JSONObject.NULL -> IntentExtraValue.NullValue
    is String -> IntentExtraValue.Text(value)
    is Boolean -> IntentExtraValue.Flag(value)
    is Number -> parseNumericExtraValue(value)
    else -> IntentExtraValue.Text(value.toString())
}

private fun parseNumericExtraValue(value: Number): IntentExtraValue = when (value) {
    is Int -> IntentExtraValue.IntValue(value)
    is Long -> IntentExtraValue.LongValue(value)
    else -> IntentExtraValue.DoubleValue(value.toDouble())
}

fun encodeProtocolReply(reply: HiddenProtocolReply): String = when (reply) {
    is HiddenProtocolReply.SuccessEmpty -> okReply(reply.id, JSONObject())
    is HiddenProtocolReply.Performed -> okReply(reply.id, JSONObject().put("performed", true))
    is HiddenProtocolReply.Unlocked -> okReply(reply.id, JSONObject().put("unlocked", true))
    is HiddenProtocolReply.Failure -> encodeFailureReply(reply)
    else -> encodeDataReply(reply)
}.toString()

private fun encodeDataReply(reply: HiddenProtocolReply): JSONObject = when (reply) {
    is HiddenProtocolReply.Apps -> okReply(reply.id, encodeAppsResult(reply.apps))
    is HiddenProtocolReply.Launch -> okReply(reply.id, encodeLaunchResult(reply.launch))
    is HiddenProtocolReply.Display -> okReply(reply.id, encodeDisplayResult(reply.description))
    is HiddenProtocolReply.Capture -> okReply(reply.id, encodeCaptureResult(reply.capture))
    else -> JSONObject()
}

private fun okReply(id: String, result: JSONObject): JSONObject =
    JSONObject().put("id", id).put("ok", true).put("result", result)

private fun encodeFailureReply(reply: HiddenProtocolReply.Failure): JSONObject {
    val error = JSONObject().put("code", reply.error.code).put("message", reply.error.message)
    if (reply.stage != null) error.put("stage", reply.stage)
    return JSONObject().put("id", reply.id).put("ok", false).put("error", error)
}

private fun encodeAppsResult(apps: List<InstalledApp>): JSONObject {
    val array = JSONArray()
    for (app in apps) {
        array.put(encodeInstalledApp(app))
    }
    return JSONObject().put("apps", array)
}

private fun encodeInstalledApp(app: InstalledApp): JSONObject {
    val launchers = JSONArray()
    for ([name, component] in app.launchers) {
        launchers.put(JSONObject().put("name", name).put("component", component))
    }
    return JSONObject().put("name", app.name).put("package", app.packageName).put("launchers", launchers)
}

private fun encodeGeometry(geometry: HiddenDisplayGeometry): JSONObject = JSONObject()
    .put("displayId", geometry.displayId)
    .put("screenWidth", geometry.screenWidth)
    .put("screenHeight", geometry.screenHeight)
    .put("rotation", geometry.rotation)

private fun encodeLaunchResult(launch: HiddenDisplayLaunch): JSONObject = encodeGeometry(launch.geometry)
    .put("taskId", launch.taskId)
    .put("hidden", launch.hidden)
    .put("generation", launch.generation)

private fun encodeDisplayResult(description: HiddenDisplayDescription): JSONObject =
    encodeGeometry(description.geometry).apply {
        if (description.taskId != null) put("taskId", description.taskId)
    }

private fun encodeCaptureResult(capture: HiddenCaptureResult): JSONObject = encodeGeometry(capture.geometry)
    .put("width", capture.width)
    .put("height", capture.height)
    .put("png", capture.pngBase64)

fun encodeProtocolEvent(event: HiddenProtocolEvent): String = when (event) {
    is HiddenProtocolEvent.Failed -> JSONObject().put("event", "failed").put("message", event.message)
    is HiddenProtocolEvent.Takeover -> JSONObject()
        .put("event", "takeover")
        .put("owner", event.owner)
        .put("generation", event.generation)
    HiddenProtocolEvent.PreviewInactive -> JSONObject().put("event", "preview-inactive")
    is HiddenProtocolEvent.PreviewActive -> JSONObject()
        .put("event", "preview-active")
        .put("width", event.width)
        .put("height", event.height)
}.toString()

fun encodeReadyEvent(reconnectPort: Int?, reconnectSecret: String?, sourceDir: String): String {
    val payload = JSONObject().put("event", "ready")
    if (reconnectPort != null && reconnectSecret != null) {
        payload.put("reconnectPort", reconnectPort)
        payload.put("reconnectSecret", reconnectSecret)
        if (sourceDir.isNotEmpty()) payload.put("sourceDir", sourceDir)
    }
    return payload.toString()
}
