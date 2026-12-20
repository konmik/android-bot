package com.zoffl.mybot.gateway.device

import com.zoffl.mybot.gateway.schedule.ScheduleAccess
import com.zoffl.mybot.gateway.schedule.TaskAction
import com.zoffl.mybot.gateway.schedule.TaskRun
import com.zoffl.mybot.gateway.schedule.TaskSchedule
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.primitive
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

data class DeviceError(val code: String, val message: String, val access: ScheduleAccess? = null)

data class DeviceWireError(val id: String, val error: DeviceError)

data class IncomingDeviceRequest(val id: String, val owner: String, val timeoutMs: Long, val operation: IncomingDeviceOperation)

data class BatchStep(val step: ControlStep, val hidden: Boolean?, val timeoutMs: Long)

sealed interface ControlStep {
    data class LaunchIntent(val spec: IntentLaunchSpec) : ControlStep
    data object Screenshot : ControlStep
    data class Tap(val x: Float, val y: Float, val screenshotId: String?, val durationMs: Int?) : ControlStep
    data class LongPress(val x: Float, val y: Float, val screenshotId: String?, val durationMs: Int?) : ControlStep
    data class Swipe(val x1: Float, val y1: Float, val x2: Float, val y2: Float, val screenshotId: String?, val durationMs: Int?) : ControlStep
    data class TypeText(val text: String) : ControlStep
    data object EditorAction : ControlStep
    data class Press(val action: String) : ControlStep
    data class Wait(val quietMs: Int) : ControlStep
}

fun controlStepCommand(step: ControlStep): String = when (step) {
    is ControlStep.LaunchIntent -> "intent"
    ControlStep.Screenshot -> "screenshot"
    is ControlStep.Tap -> "tap"
    is ControlStep.LongPress -> "long-press"
    is ControlStep.Swipe -> "swipe"
    is ControlStep.TypeText -> "type"
    ControlStep.EditorAction -> "editor-action"
    is ControlStep.Press -> "press"
    is ControlStep.Wait -> "wait"
}

sealed interface IncomingDeviceOperation {
    sealed interface Authorized : IncomingDeviceOperation
    data class Apps(val query: String?, val limit: Int?) : Authorized
    data object SearchConfig : Authorized
    data class Notification(val title: String, val body: String, val bot: String?) : Authorized
    data object ListProjects : Authorized
    data class CreateProject(val name: String, val folder: String) : Authorized
    data class DeleteProject(val folder: String) : Authorized
    data object ScheduleStatus : Authorized
    data object ScheduleList : Authorized
    data class ScheduleAddArgs(
        val cwd: String, val at: String?, val cron: String?, val timezone: String?,
        val action: TaskAction, val timeoutSeconds: Long, val name: String?,
    )
    data class ScheduleAdd(val parsed: Result<ScheduleAddArgs, DeviceError>) : Authorized
    data class ScheduleCancel(val reference: String) : Authorized
    data class ScheduleDelete(val reference: String) : Authorized
    data object Status : IncomingDeviceOperation
    data object Release : Authorized
    data class InvalidAuthorized(val error: DeviceError) : Authorized
    data class Control(val step: ControlStep, val hidden: Boolean?) : IncomingDeviceOperation
    data class Batch(val steps: List<BatchStep>) : IncomingDeviceOperation
}

data class DeviceProjectItem(val id: String, val name: String, val folder: String, val cwd: String)

data class DeviceTaskItem(
    val id: String, val name: String?, val schedule: TaskSchedule, val action: TaskAction, val cwd: String,
    val timeoutSeconds: Long, val status: String, val nextRunAt: String?, val lastRun: TaskRun?, val priorRuns: List<TaskRun>,
)

data class BatchStepResult(val command: String, val result: DeviceResult)

sealed interface DeviceResult {
    data class Apps(val apps: List<InstalledApp>) : DeviceResult
    data class SearchConfig(val engine: String, val apiKey: String?) : DeviceResult
    data object Posted : DeviceResult
    data class Projects(val projects: List<DeviceProjectItem>) : DeviceResult
    data class ProjectCreated(val project: DeviceProjectItem) : DeviceResult
    data class ProjectDeleted(val id: String) : DeviceResult
    data class ScheduleAccessResult(val access: ScheduleAccess) : DeviceResult
    data class ScheduleListResult(val tasks: List<DeviceTaskItem>, val exactAlarmsAllowed: Boolean) : DeviceResult
    data class ScheduleAdded(val task: DeviceTaskItem) : DeviceResult
    data class ScheduleRemoved(val id: String, val deleted: Boolean) : DeviceResult
    data class Status(val connected: Boolean, val active: Boolean, val owned: Boolean, val stopped: Boolean) : DeviceResult
    data object Released : DeviceResult
    data class Launched(val result: LaunchResult) : DeviceResult
    data class Captured(val result: ScreenshotResult) : DeviceResult
    data object WaitIdle : DeviceResult
    data object Completed : DeviceResult
    data class BatchResults(val entries: List<BatchStepResult>) : DeviceResult
}

@Serializable
private data class WireDeviceRequest(
    val id: String, val owner: String, val command: String,
    val args: JsonObject = buildJsonObject {}, val timeoutMs: Long = 10_000,
)

private val wireJson = Json { explicitNulls = false }
private val knownCommands = setOf("apps", "search-config", "batch", "projects", "schedule", "notification", "status", "type", "editor-action", "tap", "long-press", "swipe", "press", "intent", "wait", "screenshot", "release")

fun decodeDeviceRequest(source: String, deferAuthorizedErrors: Boolean = false): Result<IncomingDeviceRequest, DeviceWireError> {
    val raw = captureResult({ DeviceWireError("", DeviceError("invalid_request", it.message ?: "Invalid request.")) }) {
        wireJson.decodeFromString<WireDeviceRequest>(source)
    }.getOrElse { return Result.Failure(it) }
    val invalid = when {
        raw.id.length !in 1..128 || raw.owner.length !in 1..128 -> "Invalid request identity."
        raw.timeoutMs !in 1..120_000 -> "timeoutMs must be between 1 and 120000."
        raw.command !in knownCommands -> "Unknown device command."
        else -> null
    }
    if (invalid != null) return Result.Failure(DeviceWireError(raw.id, DeviceError("invalid_request", invalid)))
    val operation = parseOperation(raw.command, raw.args, raw.timeoutMs, deferAuthorizedErrors)
        .getOrElse { return Result.Failure(DeviceWireError(raw.id, it)) }
    return Result.Success(IncomingDeviceRequest(raw.id, raw.owner, raw.timeoutMs, operation))
}

fun encodeDeviceResponse(id: String, result: Result<DeviceResult, DeviceError>): String = wireJson.encodeToString(buildJsonObject {
    put("id", id)
    when (result) {
        is Result.Success -> {
            put("ok", true)
            put("result", encodeResult(result.value))
        }
        is Result.Failure -> {
            put("ok", false)
            put("error", buildJsonObject {
                put("code", result.error.code)
                put("message", result.error.message)
                result.error.access?.let { put("details", encodeScheduleAccess(it)) }
            })
        }
    }
})

private fun authorizedOperation(
    parsed: Result<IncomingDeviceOperation.Authorized, DeviceError>,
    deferErrors: Boolean,
): Result<IncomingDeviceOperation, DeviceError> = when (parsed) {
    is Result.Success -> Result.Success(parsed.value)
    is Result.Failure -> if (deferErrors) Result.Success(IncomingDeviceOperation.InvalidAuthorized(parsed.error)) else parsed
}

private fun parseOperation(
    command: String,
    args: JsonObject,
    timeoutMs: Long,
    deferAuthorizedErrors: Boolean,
): Result<IncomingDeviceOperation, DeviceError> = when (command) {
    "apps" -> authorizedOperation(parseApps(args), deferAuthorizedErrors)
    "search-config" -> authorizedOperation(if (args.isNotEmpty()) invalid("Search settings do not accept arguments.") else Result.Success(IncomingDeviceOperation.SearchConfig), deferAuthorizedErrors)
    "notification" -> authorizedOperation(parseNotification(args), deferAuthorizedErrors)
    "projects" -> authorizedOperation(parseProjectOp(args), deferAuthorizedErrors)
    "schedule" -> authorizedOperation(parseScheduleOp(args), deferAuthorizedErrors)
    "status" -> Result.Success(IncomingDeviceOperation.Status)
    "release" -> Result.Success(IncomingDeviceOperation.Release)
    "batch" -> parseBatch(args, timeoutMs)
    else -> parseControl(command, args).let { r -> when (r) { is Result.Failure -> r; is Result.Success -> Result.Success(IncomingDeviceOperation.Control(r.value.first, r.value.second)) } }
}

private fun parseApps(args: JsonObject): Result<IncomingDeviceOperation.Authorized, DeviceError> {
    val query = optionalString(args, "query").getOrElse { return Result.Failure(it) }
    val limit = optionalInt(args, "limit", 1, 200).getOrElse { return Result.Failure(it) }
    return Result.Success(IncomingDeviceOperation.Apps(query, limit))
}

private fun parseNotification(args: JsonObject): Result<IncomingDeviceOperation.Authorized, DeviceError> {
    fun req(name: String): Result<String, DeviceError> =
        (args[name] as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }?.let { Result.Success(it.content) }
            ?: Result.Failure(DeviceError("invalid_argument", "$name must be a nonempty string."))
    val bot = if ("bot" in args) req("bot").getOrElse { return Result.Failure(it) } else null
    val title = req("title").getOrElse { return Result.Failure(it) }
    val body = req("body").getOrElse { return Result.Failure(it) }
    return Result.Success(IncomingDeviceOperation.Notification(title, body, bot))
}

private fun parseProjectOp(args: JsonObject): Result<IncomingDeviceOperation.Authorized, DeviceError> {
    fun req(key: String) = (args[key] as? JsonPrimitive)?.takeIf { it.isString }?.let { Result.Success(it.content) } ?: invalid("$key must be a string.")
    return when (req("operation").getOrElse { return Result.Failure(it) }) {
        "list" -> Result.Success(IncomingDeviceOperation.ListProjects)
        "create" -> {
            val name = req("name").getOrElse { return Result.Failure(it) }
            val folder = req("folder").getOrElse { return Result.Failure(it) }
            Result.Success(IncomingDeviceOperation.CreateProject(name, folder))
        }
        "delete" -> Result.Success(IncomingDeviceOperation.DeleteProject(req("id").getOrElse { return Result.Failure(it) }))
        else -> invalid("Unknown project operation.")
    }
}

private fun parseScheduleOp(args: JsonObject): Result<IncomingDeviceOperation.Authorized, DeviceError> {
    val op = optionalString(args, "operation").getOrElse { return Result.Failure(it) }
    return when (op) {
        "status" -> Result.Success(IncomingDeviceOperation.ScheduleStatus)
        "list" -> Result.Success(IncomingDeviceOperation.ScheduleList)
        "cancel", "delete" -> {
            val ref = optionalString(args, "id").getOrElse { return Result.Failure(it) } ?: return invalid("id is required.")
            Result.Success(if (op == "delete") IncomingDeviceOperation.ScheduleDelete(ref) else IncomingDeviceOperation.ScheduleCancel(ref))
        }
        "add" -> Result.Success(IncomingDeviceOperation.ScheduleAdd(parseScheduleAdd(args)))
        else -> invalid("Unknown schedule operation.")
    }
}

private fun parseScheduleAdd(args: JsonObject): Result<IncomingDeviceOperation.ScheduleAddArgs, DeviceError> {
    val cwd = optionalString(args, "cwd").getOrElse { return Result.Failure(it) } ?: return invalid("cwd is required.")
    val at = optionalString(args, "at").getOrElse { return Result.Failure(it) }
    val cron = optionalString(args, "cron").getOrElse { return Result.Failure(it) }
    val tz = optionalString(args, "timezone").getOrElse { return Result.Failure(it) }
    val name = optionalString(args, "name").getOrElse { return Result.Failure(it) }
    val timeout = if ("timeoutSeconds" in args) {
        (args["timeoutSeconds"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
            ?: return invalid("timeoutSeconds must be an integer.")
    } else 300L
    val rawAction = args["action"] as? JsonObject ?: return invalid("action is required.")
    val action = parseTaskAction(rawAction).getOrElse { return Result.Failure(it) }
    return Result.Success(IncomingDeviceOperation.ScheduleAddArgs(cwd, at, cron, tz, action, timeout, name))
}

private fun parseTaskAction(obj: JsonObject): Result<TaskAction, DeviceError> = when (obj.primitive("type")?.content) {
    "pi" -> optionalString(obj, "prompt").getOrElse { return Result.Failure(it) }?.let { Result.Success(TaskAction.Pi(it)) } ?: invalid("prompt is required.")
    "shell" -> optionalString(obj, "command").getOrElse { return Result.Failure(it) }?.let { Result.Success(TaskAction.Shell(it)) } ?: invalid("command is required.")
    "intent" -> {
        val intentObj = obj["intent"] as? JsonObject ?: return invalid("intent is required.")
        val mode = optionalString(intentObj, "mode").getOrElse { return Result.Failure(it) } ?: "activity"
        when (mode) {
            "activity" -> {}
            "broadcast", "service" -> return Result.Failure(DeviceError("policy_denied", "Scheduled intents must launch an activity on a virtual display."))
            else -> return invalid("Intent mode must be activity, broadcast, or service.")
        }
        val hidden = optionalBool(intentObj, "hidden").getOrElse { return Result.Failure(it) }
        if (hidden == false) return Result.Failure(DeviceError("policy_denied", "This conversation can only control an app on a virtual display."))
        if (listOf("ref", "text", "description", "resourceId", "until").any(intentObj::containsKey)) {
            return Result.Failure(DeviceError("disabled", "Selectors are disabled. Use the phone screenshot tool."))
        }
        val spec = decodeIntentSpec(intentObj).getOrElse { return Result.Failure(it) }
        Result.Success(TaskAction.AndroidIntent(spec))
    }
    else -> invalid("Invalid schedule action.")
}

private fun parseBatch(args: JsonObject, batchTimeout: Long): Result<IncomingDeviceOperation, DeviceError> {
    val actions = args["actions"] as? JsonArray ?: return invalid("batch requires an actions array.")
    if (actions.size !in 1..22) return invalid("A batch requires between 1 and 22 actions.")
    var duration = 0L
    val steps = actions.map { entry ->
        val action = entry as? JsonObject ?: return invalid("Each batch action must be an object.")
        val command = (action["command"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return invalid("Each batch action requires a command.")
        val subArgs = if ("args" in action) action["args"] as? JsonObject ?: return invalid("Action args must be an object.") else buildJsonObject {}
        val timeout = if ("timeoutMs" in action) (action["timeoutMs"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
            ?: return invalid("Action timeoutMs must be an integer.") else 10_000L
        if (timeout !in 1..120_000) return invalid("Action timeoutMs must be between 1 and 120000.")
        duration += timeout
        if (duration > batchTimeout) return invalid("Batch action timeouts exceed the batch timeout.")
        val parsed = parseControl(command, subArgs).getOrElse { return Result.Failure(it) }
        BatchStep(parsed.first, parsed.second, timeout)
    }
    return Result.Success(IncomingDeviceOperation.Batch(steps))
}

private fun parseControl(command: String, args: JsonObject): Result<Pair<ControlStep, Boolean?>, DeviceError> {
    if (listOf("ref", "text", "description", "resourceId", "until").any(args::containsKey)) {
        return Result.Failure(DeviceError("disabled", "Selectors are disabled. Use the phone screenshot tool."))
    }
    val hidden = optionalBool(args, "hidden").getOrElse { return Result.Failure(it) }
    val step: ControlStep = when (command) {
        "intent" -> ControlStep.LaunchIntent(decodeIntentSpec(args).getOrElse { return Result.Failure(it) })
        "screenshot" -> ControlStep.Screenshot
        "tap", "long-press" -> {
            val x = coord(args, "x").getOrElse { return Result.Failure(it) }
            val y = coord(args, "y").getOrElse { return Result.Failure(it) }
            val sid = optionalString(args, "screenshotId").getOrElse { return Result.Failure(it) }
            val dur = optionalInt(args, "durationMs", 1, 5000).getOrElse { return Result.Failure(it) }
            if (command == "tap") ControlStep.Tap(x, y, sid, dur) else ControlStep.LongPress(x, y, sid, dur)
        }
        "swipe" -> {
            val x1 = coord(args, "x1").getOrElse { return Result.Failure(it) }
            val y1 = coord(args, "y1").getOrElse { return Result.Failure(it) }
            val x2 = coord(args, "x2").getOrElse { return Result.Failure(it) }
            val y2 = coord(args, "y2").getOrElse { return Result.Failure(it) }
            val sid = optionalString(args, "screenshotId").getOrElse { return Result.Failure(it) }
            val dur = optionalInt(args, "durationMs", 1, 5000).getOrElse { return Result.Failure(it) }
            ControlStep.Swipe(x1, y1, x2, y2, sid, dur)
        }
        "type" -> ControlStep.TypeText(optionalString(args, "value").getOrElse { return Result.Failure(it) } ?: return invalid("type requires value"))
        "editor-action" -> if ("action" in args) return invalid("editor-action invokes the element's current IME action") else ControlStep.EditorAction
        "press" -> ControlStep.Press(optionalString(args, "action").getOrElse { return Result.Failure(it) } ?: return invalid("press requires action"))
        "wait" -> {
            if (optionalBool(args, "idle").getOrElse { return Result.Failure(it) } != true) return Result.Failure(DeviceError("disabled", "Only idle waits are available"))
            ControlStep.Wait(optionalInt(args, "quietMs", 50, 10000).getOrElse { return Result.Failure(it) } ?: 500)
        }
        else -> return Result.Failure(DeviceError("unknown_command", "Unknown device command $command"))
    }
    return Result.Success(step to hidden)
}

fun decodeIntentSpec(args: JsonObject): Result<IntentLaunchSpec, DeviceError> {
    val uri = optionalString(args, "uri").getOrElse { return Result.Failure(it) }
    val action = optionalString(args, "action").getOrElse { return Result.Failure(it) }
    val data = optionalString(args, "data").getOrElse { return Result.Failure(it) }
    val type = optionalString(args, "type").getOrElse { return Result.Failure(it) }
    val pkg = optionalString(args, "package").getOrElse { return Result.Failure(it) }
    val component = optionalString(args, "component").getOrElse { return Result.Failure(it) }
    val categories = args["categories"]?.let { value ->
        if (value !is JsonArray || value.any { (it as? JsonPrimitive)?.isString != true }) return invalid("categories must contain strings")
        value.map { it.jsonPrimitive.content }
    }.orEmpty()
    val extras = args["extras"]?.let { value ->
        if (value !is JsonObject) return invalid("Intent extras must be primitive values")
        buildMap {
            for ((k, v) in value) {
                val p = v as? JsonPrimitive ?: return invalid("Intent extras must be primitive values")
                put(k, when {
                    p == JsonNull -> IntentExtraValue.NullValue
                    p.isString -> IntentExtraValue.Text(p.content)
                    p.booleanOrNull != null -> IntentExtraValue.Flag(p.boolean)
                    p.intOrNull != null -> IntentExtraValue.IntValue(p.int)
                    p.longOrNull != null -> IntentExtraValue.LongValue(p.long)
                    p.doubleOrNull != null -> IntentExtraValue.DoubleValue(p.double)
                    else -> return invalid("Invalid intent extra.")
                })
            }
        }
    }.orEmpty()
    val spec = IntentLaunchSpec(uri, action, data, type, pkg, component, categories, extras)
    DeviceActions.validateIntent(spec).handleFailure { return Result.Failure(it) }
    return Result.Success(spec)
}

private fun encodeResult(result: DeviceResult): JsonElement = when (result) {
    is DeviceResult.Apps -> buildJsonObject {
        put("apps", JsonArray(result.apps.map { app ->
            buildJsonObject {
                put("name", app.name)
                put("package", app.packageName)
                put("launchers", JsonArray(app.launchers.map { launcher ->
                    buildJsonObject { put("name", launcher.name); put("component", launcher.component) }
                }))
            }
        }))
    }
    is DeviceResult.SearchConfig -> buildJsonObject { put("engine", result.engine); result.apiKey?.let { put("apiKey", it) } }
    DeviceResult.Posted -> buildJsonObject { put("posted", true) }
    is DeviceResult.Projects -> buildJsonObject { put("projects", JsonArray(result.projects.map(::encodeProject))) }
    is DeviceResult.ProjectCreated -> buildJsonObject { put("project", encodeProject(result.project)) }
    is DeviceResult.ProjectDeleted -> buildJsonObject { put("deleted", true); put("id", result.id) }
    is DeviceResult.ScheduleAccessResult -> encodeScheduleAccess(result.access)
    is DeviceResult.ScheduleListResult -> buildJsonObject {
        put("tasks", JsonArray(result.tasks.map(::encodeTask)))
        put("exactAlarmsAllowed", result.exactAlarmsAllowed)
    }
    is DeviceResult.ScheduleAdded -> buildJsonObject { put("task", encodeTask(result.task)) }
    is DeviceResult.ScheduleRemoved -> buildJsonObject { put(if (result.deleted) "deleted" else "cancelled", true); put("id", result.id) }
    is DeviceResult.Status -> buildJsonObject {
        put("connected", result.connected); put("active", result.active); put("owned", result.owned); put("stopped", result.stopped)
    }
    DeviceResult.Released -> buildJsonObject { put("released", true) }
    is DeviceResult.Launched -> buildJsonObject {
        put("hidden", result.result.hidden)
        result.result.displayId?.let { put("displayId", it) }
        result.result.taskId?.let { put("taskId", it) }
    }
    is DeviceResult.Captured -> buildJsonObject {
        val r = result.result
        put("screenshotId", r.screenshotId); put("displayId", r.displayId); put("rotation", r.rotation)
        put("path", r.path); put("width", r.width); put("height", r.height)
        put("screenWidth", r.screenWidth); put("screenHeight", r.screenHeight)
        put("scaleX", r.scaleX); put("scaleY", r.scaleY)
    }
    DeviceResult.WaitIdle -> buildJsonObject { put("idle", true) }
    DeviceResult.Completed -> buildJsonObject {}
    is DeviceResult.BatchResults -> buildJsonObject {
        put("results", JsonArray(result.entries.map { buildJsonObject { put("command", it.command); put("result", encodeResult(it.result)) } }))
    }
}

private fun encodeProject(item: DeviceProjectItem) = buildJsonObject {
    put("id", item.id); put("name", item.name); put("folder", item.folder); put("cwd", item.cwd)
}

private fun encodeScheduleAccess(access: ScheduleAccess) = buildJsonObject {
    put("exactAlarmsAllowed", access.exactAlarmsAllowed)
    put("notificationsAllowed", access.notificationsAllowed)
    put("settingsIntent", buildJsonObject { put("action", access.settingsAction); put("data", access.settingsData) })
}

private fun encodeTask(task: DeviceTaskItem) = buildJsonObject {
    put("id", task.id)
    put("name", task.name)
    put("schedule", when (val s = task.schedule) {
        is TaskSchedule.At -> buildJsonObject { put("type", "at"); put("at", s.at) }
        is TaskSchedule.Cron -> buildJsonObject { put("type", "cron"); put("cron", s.cron); put("timezone", s.timezone) }
    })
    put("action", when (val a = task.action) {
        is TaskAction.Pi -> buildJsonObject { put("type", "pi"); put("prompt", a.prompt) }
        is TaskAction.Shell -> buildJsonObject { put("type", "shell"); put("command", a.command) }
        is TaskAction.AndroidIntent -> buildJsonObject {
            put("type", "intent")
            put("intent", JsonObject(encodeIntentSpec(a.intent) + ("mode" to JsonPrimitive("activity"))))
        }
    })
    put("cwd", task.cwd); put("timeoutSeconds", task.timeoutSeconds); put("status", task.status)
    put("nextRunAt", task.nextRunAt)
    put("lastRun", task.lastRun?.let(::encodeRun) ?: JsonNull)
    put("priorRuns", JsonArray(task.priorRuns.map(::encodeRun)))
}

private fun encodeRun(run: TaskRun) = buildJsonObject {
    put("due", run.due); put("startedAt", run.startedAt); put("status", run.status)
    put("finishedAt", run.finishedAt)
    put("output", run.output)
    put("error", run.error)
}

fun encodeIntentSpec(spec: IntentLaunchSpec) = buildJsonObject {
    spec.uri?.let { put("uri", it) }; spec.action?.let { put("action", it) }
    spec.data?.let { put("data", it) }; spec.type?.let { put("type", it) }
    spec.packageName?.let { put("package", it) }; spec.component?.let { put("component", it) }
    if (spec.categories.isNotEmpty()) put("categories", JsonArray(spec.categories.map(::JsonPrimitive)))
    if (spec.extras.isNotEmpty()) put("extras", buildJsonObject {
        spec.extras.forEach { (k, v) ->
            when (v) {
                IntentExtraValue.NullValue -> put(k, JsonNull)
                is IntentExtraValue.Text -> put(k, v.value)
                is IntentExtraValue.Flag -> put(k, v.value)
                is IntentExtraValue.IntValue -> put(k, v.value)
                is IntentExtraValue.LongValue -> put(k, v.value)
                is IntentExtraValue.DoubleValue -> put(k, v.value)
            }
        }
    })
}

private fun invalid(message: String) = Result.Failure(DeviceError("invalid_arguments", message))

private fun optionalString(args: JsonObject, name: String): Result<String?, DeviceError> {
    val value = args[name] ?: return Result.Success(null)
    return (value as? JsonPrimitive)?.takeIf { it.isString }?.let { Result.Success(it.content) } ?: invalid("$name must be a string.")
}

private fun optionalBool(args: JsonObject, name: String): Result<Boolean?, DeviceError> {
    val value = args[name] ?: return Result.Success(null)
    return (value as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull?.let { Result.Success(it) } ?: invalid("$name must be a boolean")
}

private fun optionalInt(args: JsonObject, name: String, min: Int, max: Int): Result<Int?, DeviceError> {
    val value = args[name] ?: return Result.Success(null)
    val n = (value as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull ?: return invalid("Invalid $name")
    return if (n in min..max) Result.Success(n) else invalid("Invalid $name")
}

private fun coord(args: JsonObject, name: String): Result<Float, DeviceError> {
    val value = (args[name] as? JsonPrimitive)?.takeUnless { it.isString }?.floatOrNull
    return if (value != null && value.isFinite() && value >= 0f) Result.Success(value) else invalid("Invalid coordinate $name")
}
