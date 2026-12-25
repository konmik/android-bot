package com.zoffl.android.bot.gateway.device

import com.zoffl.android.bot.gateway.schedule.TaskAction
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.appJson
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.getOrElse
import kotlinx.serialization.Serializable

@Serializable
private data class WireDeviceRequestHeader(
    val id: String,
    val owner: String,
    val command: String,
    val timeoutMs: ExplicitLong = ABSENT_LONG,
)

@Serializable
private data class WireAppsRequestArgs(
    val query: ExplicitString = ABSENT_STRING,
    val limit: ExplicitInt = ABSENT_INT,
)

@Serializable
private data class WireNotificationRequestArgs(
    val title: ExplicitString = ABSENT_STRING,
    val body: ExplicitString = ABSENT_STRING,
    val bot: ExplicitString = ABSENT_STRING,
)

@Serializable
private data class WireProjectRequestArgs(
    val operation: ExplicitString = ABSENT_STRING,
    val name: ExplicitString = ABSENT_STRING,
    val folder: ExplicitString = ABSENT_STRING,
    val id: ExplicitString = ABSENT_STRING,
)

@Serializable
private data class WireScheduleOpArgs(
    val operation: ExplicitString = ABSENT_STRING,
    val id: ExplicitString = ABSENT_STRING,
)

@Serializable
private data class WireScheduleAddRequestArgs(
    val cwd: ExplicitString = ABSENT_STRING,
    val at: ExplicitString = ABSENT_STRING,
    val cron: ExplicitString = ABSENT_STRING,
    val timezone: ExplicitString = ABSENT_STRING,
    val name: ExplicitString = ABSENT_STRING,
    val timeoutSeconds: ExplicitLong = ABSENT_LONG,
)

@Serializable
private data class WireTaskActionHeader(
    val type: ExplicitString = ABSENT_STRING,
    val prompt: ExplicitString = ABSENT_STRING,
    val command: ExplicitString = ABSENT_STRING,
)

@Serializable
private data class WireScheduleIntentMeta(
    val mode: ExplicitString = ABSENT_STRING,
    val hidden: ExplicitBoolean = ABSENT_BOOLEAN,
)

private val knownCommands = setOf("apps", "search-config", "batch", "projects", "schedule", "notification", "status", "type", "editor-action", "tap", "long-press", "swipe", "press", "intent", "wait", "screenshot", "release")

private data class ValidatedRequestHeader(
    val id: String,
    val owner: String,
    val command: String,
    val argsJson: String,
    val timeoutMs: Long,
)

fun decodeDeviceRequest(source: String, deferAuthorizedErrors: Boolean = false): Result<IncomingDeviceRequest, DeviceWireError> {
    val header = decodeValidatedRequestHeader(source).getOrElse { return Result.Failure(it) }
    val operation = parseOperation(header.command, header.argsJson, header.timeoutMs, deferAuthorizedErrors)
        .getOrElse { return Result.Failure(DeviceWireError(header.id, it)) }
    return Result.Success(IncomingDeviceRequest(header.id, header.owner, header.timeoutMs, operation))
}

private fun decodeValidatedRequestHeader(source: String): Result<ValidatedRequestHeader, DeviceWireError> {
    val raw = decodeRequestHeader(source).getOrElse { return Result.Failure(it) }
    val argsJson = extractRequestArgsJson(source).getOrElse { return Result.Failure(it) }
    return buildValidatedRequestHeader(source, raw, argsJson)
}

private fun buildValidatedRequestHeader(
    source: String,
    raw: WireDeviceRequestHeader,
    argsJson: String,
): Result<ValidatedRequestHeader, DeviceWireError> {
    val timeoutMs = resolveRequestTimeout(source, raw).getOrElse { return Result.Failure(it) }
    val invalid = validateRequestHeaderMessage(raw, timeoutMs)
    if (invalid != null) return Result.Failure(DeviceWireError(raw.id, DeviceError("invalid_request", invalid)))
    return Result.Success(ValidatedRequestHeader(raw.id, raw.owner, raw.command, argsJson, timeoutMs))
}

private fun decodeRequestHeader(source: String): Result<WireDeviceRequestHeader, DeviceWireError> =
    captureResult({ DeviceWireError("", DeviceError("invalid_request", it.message ?: "Invalid request.")) }) {
        appJson.decodeFromString<WireDeviceRequestHeader>(source)
    }

private fun extractRequestArgsJson(source: String): Result<String, DeviceWireError> {
    val argsJson = extractTopLevelJsonField(source, "args") ?: "{}"
    if (topLevelJsonKeys(argsJson) == null) {
        return Result.Failure(DeviceWireError("", DeviceError("invalid_request", "Invalid request.")))
    }
    return Result.Success(argsJson)
}

private fun resolveRequestTimeout(source: String, raw: WireDeviceRequestHeader): Result<Long, DeviceWireError> {
    if (isQuotedDeviceJsonField(source, "timeoutMs")) {
        return Result.Failure(DeviceWireError(raw.id, DeviceError("invalid_request", "timeoutMs must be an integer.")))
    }
    return Result.Success(raw.timeoutMs.orNull() ?: 10_000L)
}

private fun isValidIdentityLength(value: String): Boolean = value.length in 1..128

private fun hasValidRequestIdentity(raw: WireDeviceRequestHeader): Boolean =
    isValidIdentityLength(raw.id) && isValidIdentityLength(raw.owner)

private fun validateRequestHeaderMessage(raw: WireDeviceRequestHeader, timeoutMs: Long): String? {
    if (!hasValidRequestIdentity(raw)) return "Invalid request identity."
    if (!isValidDeviceRequestTimeout(timeoutMs)) return "timeoutMs must be between 1 and 120000."
    if (raw.command !in knownCommands) return "Unknown device command."
    return null
}

private fun authorizedOperation(
    parsed: Result<IncomingDeviceOperation.Authorized, DeviceError>,
    deferErrors: Boolean,
): Result<IncomingDeviceOperation, DeviceError> = when (parsed) {
    is Result.Success -> Result.Success(parsed.value)
    is Result.Failure -> if (deferErrors) Result.Success(IncomingDeviceOperation.InvalidAuthorized(parsed.error)) else parsed
}

private fun authorizedParsers(): Map<String, (String) -> Result<IncomingDeviceOperation.Authorized, DeviceError>> = mapOf(
    "apps" to ::parseApps,
    "search-config" to ::parseSearchConfig,
    "notification" to ::parseNotification,
    "projects" to ::parseProjectOp,
    "schedule" to ::parseScheduleOp,
)

private fun parseSearchConfig(argsJson: String): Result<IncomingDeviceOperation.Authorized, DeviceError> =
    if (topLevelJsonKeys(argsJson).orEmpty().isNotEmpty()) invalidDeviceArgument("Search settings do not accept arguments.")
    else Result.Success(IncomingDeviceOperation.SearchConfig)

private fun parseOperation(
    command: String,
    argsJson: String,
    timeoutMs: Long,
    deferAuthorizedErrors: Boolean,
): Result<IncomingDeviceOperation, DeviceError> {
    val authorizedParser = authorizedParsers()[command]
    if (authorizedParser != null) return authorizedOperation(authorizedParser(argsJson), deferAuthorizedErrors)
    return parseStandardOperation(command, argsJson, timeoutMs)
}

private fun parseStandardOperation(
    command: String,
    argsJson: String,
    timeoutMs: Long,
): Result<IncomingDeviceOperation, DeviceError> {
    if (command == "status") return Result.Success(IncomingDeviceOperation.Status)
    if (command == "release") return Result.Success(IncomingDeviceOperation.Release)
    if (command == "batch") return parseDeviceBatch(argsJson, timeoutMs)
    return parseControlOperation(command, argsJson)
}

private fun parseControlOperation(command: String, argsJson: String): Result<IncomingDeviceOperation, DeviceError> =
    when (val r = parseDeviceControl(command, argsJson)) {
        is Result.Failure -> r
        is Result.Success -> Result.Success(IncomingDeviceOperation.Control(r.value.first, r.value.second))
    }

private fun parseApps(argsJson: String): Result<IncomingDeviceOperation.Authorized, DeviceError> {
    rejectQuotedDeviceField(argsJson, "limit").getOrElse { return Result.Failure(it) }
    val args = decodeAppsArgs(argsJson).getOrElse { return Result.Failure(it) }
    val limit = parseOptionalAppsLimit(args.limit.orNull()).getOrElse { return Result.Failure(it) }
    return Result.Success(IncomingDeviceOperation.Apps(args.query.orNull(), limit))
}

private fun decodeAppsArgs(argsJson: String): Result<WireAppsRequestArgs, DeviceError> =
    captureResult({ DeviceError("invalid_arguments", "Invalid apps arguments.") }) {
        appJson.decodeFromString<WireAppsRequestArgs>(argsJson)
    }

private fun parseOptionalAppsLimit(limit: Int?): Result<Int?, DeviceError> {
    if (limit == null) return Result.Success(null)
    return validateAppsLimit(limit)
}

private fun validateAppsLimit(limit: Int): Result<Int?, DeviceError> =
    if (isValidAppsLimit(limit)) Result.Success(limit) else invalidDeviceArgument("Invalid limit")

private fun isValidAppsLimit(limit: Int): Boolean {
    if (limit < 1) return false
    return isAtMostMaxAppsLimit(limit)
}

private fun isAtMostMaxAppsLimit(limit: Int): Boolean = limit <= 200

private fun parseNotification(argsJson: String): Result<IncomingDeviceOperation.Authorized, DeviceError> {
    val args = decodeNotificationArgs(argsJson).getOrElse { return Result.Failure(it) }
    val bot = parseOptionalNotificationBot(argsJson, args).getOrElse { return Result.Failure(it) }
    return buildNotificationOperation(args, bot)
}

private fun decodeNotificationArgs(argsJson: String): Result<WireNotificationRequestArgs, DeviceError> =
    captureResult({ DeviceError("invalid_argument", "Notification arguments must be nonempty strings.") }) {
        appJson.decodeFromString<WireNotificationRequestArgs>(argsJson)
    }

private fun parseOptionalNotificationBot(argsJson: String, args: WireNotificationRequestArgs): Result<String?, DeviceError> {
    if ("bot" !in topLevelJsonKeys(argsJson).orEmpty()) return Result.Success(null)
    return requireNonBlankArg(args.bot.orNull(), "bot")
}

private fun buildNotificationOperation(
    args: WireNotificationRequestArgs,
    bot: String?,
): Result<IncomingDeviceOperation.Authorized, DeviceError> {
    val title = requireNonBlankArg(args.title.orNull(), "title").getOrElse { return Result.Failure(it) }
    val body = requireNonBlankArg(args.body.orNull(), "body").getOrElse { return Result.Failure(it) }
    return Result.Success(IncomingDeviceOperation.Notification(title, body, bot))
}

private fun requireNonBlankArg(value: String?, field: String): Result<String, DeviceError> =
    if (value != null && value.isNotBlank()) Result.Success(value)
    else Result.Failure(DeviceError("invalid_argument", "$field must be a nonempty string."))

private fun projectOpParsers(): Map<String, (WireProjectRequestArgs) -> Result<IncomingDeviceOperation.Authorized, DeviceError>> = mapOf(
    "list" to { Result.Success(IncomingDeviceOperation.ListProjects) },
    "create" to ::parseCreateProjectOp,
    "delete" to ::parseDeleteProjectOp,
)

private fun parseProjectOp(argsJson: String): Result<IncomingDeviceOperation.Authorized, DeviceError> {
    val args = decodeProjectArgs(argsJson).getOrElse { return Result.Failure(it) }
    val op = args.operation.orNull() ?: return invalidDeviceArgument("operation must be a string.")
    val parser = projectOpParsers()[op] ?: return invalidDeviceArgument("Unknown project operation.")
    return parser(args)
}

private fun decodeProjectArgs(argsJson: String): Result<WireProjectRequestArgs, DeviceError> =
    captureResult({ DeviceError("invalid_arguments", "Invalid project arguments.") }) {
        appJson.decodeFromString<WireProjectRequestArgs>(argsJson)
    }

private fun parseCreateProjectOp(args: WireProjectRequestArgs): Result<IncomingDeviceOperation.Authorized, DeviceError> {
    val name = args.name.orNull() ?: return invalidDeviceArgument("name must be a string.")
    val folder = args.folder.orNull() ?: return invalidDeviceArgument("folder must be a string.")
    return Result.Success(IncomingDeviceOperation.CreateProject(name, folder))
}

private fun parseDeleteProjectOp(args: WireProjectRequestArgs): Result<IncomingDeviceOperation.Authorized, DeviceError> {
    val id = args.id.orNull() ?: return invalidDeviceArgument("id must be a string.")
    return Result.Success(IncomingDeviceOperation.DeleteProject(id))
}

private fun scheduleOpParsers(): Map<String, (WireScheduleOpArgs, String) -> Result<IncomingDeviceOperation.Authorized, DeviceError>> = mapOf(
    "status" to { _, _ -> Result.Success(IncomingDeviceOperation.ScheduleStatus) },
    "list" to { _, _ -> Result.Success(IncomingDeviceOperation.ScheduleList) },
    "cancel" to { args, _ -> parseScheduleCancelOp(args) },
    "delete" to { args, _ -> parseScheduleDeleteOp(args) },
    "add" to { _, argsJson -> Result.Success(IncomingDeviceOperation.ScheduleAdd(parseScheduleAdd(argsJson))) },
)

private fun parseScheduleOp(argsJson: String): Result<IncomingDeviceOperation.Authorized, DeviceError> {
    val args = decodeScheduleOpArgs(argsJson).getOrElse { return Result.Failure(it) }
    val op = args.operation.orNull() ?: return invalidDeviceArgument("Unknown schedule operation.")
    val parser = scheduleOpParsers()[op] ?: return invalidDeviceArgument("Unknown schedule operation.")
    return parser(args, argsJson)
}

private fun decodeScheduleOpArgs(argsJson: String): Result<WireScheduleOpArgs, DeviceError> =
    captureResult({ DeviceError("invalid_arguments", "Invalid schedule arguments.") }) {
        appJson.decodeFromString<WireScheduleOpArgs>(argsJson)
    }

private fun parseScheduleCancelOp(args: WireScheduleOpArgs): Result<IncomingDeviceOperation.Authorized, DeviceError> {
    val ref = args.id.orNull() ?: return invalidDeviceArgument("id is required.")
    return Result.Success(IncomingDeviceOperation.ScheduleCancel(ref))
}

private fun parseScheduleDeleteOp(args: WireScheduleOpArgs): Result<IncomingDeviceOperation.Authorized, DeviceError> {
    val ref = args.id.orNull() ?: return invalidDeviceArgument("id is required.")
    return Result.Success(IncomingDeviceOperation.ScheduleDelete(ref))
}

private fun parseScheduleAdd(argsJson: String): Result<IncomingDeviceOperation.ScheduleAddArgs, DeviceError> {
    rejectQuotedDeviceField(argsJson, "timeoutSeconds").getOrElse { return Result.Failure(it) }
    val args = captureResult({ DeviceError("invalid_arguments", "Invalid schedule arguments.") }) {
        appJson.decodeFromString<WireScheduleAddRequestArgs>(argsJson)
    }.getOrElse { return Result.Failure(it) }
    val cwd = args.cwd.orNull() ?: return invalidDeviceArgument("cwd is required.")
    val timeout = args.timeoutSeconds.orNull() ?: 300L
    val actionJson = extractTopLevelJsonField(argsJson, "action") ?: return invalidDeviceArgument("action is required.")
    if (topLevelJsonKeys(actionJson) == null) return invalidDeviceArgument("action is required.")
    val action = parseTaskAction(actionJson).getOrElse { return Result.Failure(it) }
    return Result.Success(IncomingDeviceOperation.ScheduleAddArgs(cwd, args.at.orNull(), args.cron.orNull(), args.timezone.orNull(), action, timeout, args.name.orNull()))
}

private fun taskActionParsers(): Map<String, (WireTaskActionHeader, String) -> Result<TaskAction, DeviceError>> = mapOf(
    "pi" to { header, _ -> parsePiTaskAction(header) },
    "shell" to { header, _ -> parseShellTaskAction(header) },
    "intent" to { _, actionJson -> parseIntentTaskAction(actionJson) },
)

private fun parseTaskAction(actionJson: String): Result<TaskAction, DeviceError> {
    val header = decodeTaskActionHeader(actionJson).getOrElse { return Result.Failure(it) }
    val type = header.type.orNull() ?: return invalidDeviceArgument("Invalid schedule action.")
    val parser = taskActionParsers()[type] ?: return invalidDeviceArgument("Invalid schedule action.")
    return parser(header, actionJson)
}

private fun decodeTaskActionHeader(actionJson: String): Result<WireTaskActionHeader, DeviceError> =
    captureResult({ DeviceError("invalid_arguments", "Invalid schedule action.") }) {
        appJson.decodeFromString<WireTaskActionHeader>(actionJson)
    }

private fun parsePiTaskAction(header: WireTaskActionHeader): Result<TaskAction, DeviceError> {
    val prompt = header.prompt.orNull() ?: return invalidDeviceArgument("prompt is required.")
    return Result.Success(TaskAction.Pi(prompt))
}

private fun parseShellTaskAction(header: WireTaskActionHeader): Result<TaskAction, DeviceError> {
    val command = header.command.orNull() ?: return invalidDeviceArgument("command is required.")
    return Result.Success(TaskAction.Shell(command))
}

private fun parseIntentTaskAction(actionJson: String): Result<TaskAction, DeviceError> {
    val intentJson = extractScheduledIntentJson(actionJson).getOrElse { return Result.Failure(it) }
    val spec = decodeDeviceIntentSpecJson(intentJson).getOrElse { return Result.Failure(it) }
    return Result.Success(TaskAction.AndroidIntent(spec))
}

private fun extractScheduledIntentJson(actionJson: String): Result<String, DeviceError> {
    val intentJson = extractTopLevelJsonField(actionJson, "intent") ?: return invalidDeviceArgument("intent is required.")
    val intentKeys = topLevelJsonKeys(intentJson) ?: return invalidDeviceArgument("intent is required.")
    validateScheduledIntentMeta(intentJson, intentKeys).getOrElse { return Result.Failure(it) }
    return Result.Success(intentJson)
}

private fun validateScheduledIntentMeta(intentJson: String, intentKeys: Set<String>): Result<Unit, DeviceError> {
    val meta = decodeScheduledIntentMeta(intentJson).getOrElse { return Result.Failure(it) }
    validateScheduledIntentPolicy(meta).getOrElse { return Result.Failure(it) }
    return rejectDeviceSelectorFields(intentKeys)
}

private fun decodeScheduledIntentMeta(intentJson: String): Result<WireScheduleIntentMeta, DeviceError> {
    rejectQuotedDeviceField(intentJson, "hidden").getOrElse { return Result.Failure(it) }
    return captureResult({ DeviceError("invalid_arguments", "Invalid intent arguments.") }) {
        appJson.decodeFromString<WireScheduleIntentMeta>(intentJson)
    }
}

private fun validateScheduledIntentPolicy(meta: WireScheduleIntentMeta): Result<Unit, DeviceError> {
    val mode = meta.mode.orNull() ?: "activity"
    val modeError = scheduledIntentModeError(mode)
    if (modeError != null) return Result.Failure(modeError)
    if (meta.hidden.orNull() == false) {
        return Result.Failure(DeviceError("policy_denied", "This conversation can only control an app on a virtual display."))
    }
    return Result.Success(Unit)
}

private fun scheduledIntentModeError(mode: String): DeviceError? {
    if (mode == "activity") return null
    if (mode == "broadcast" || mode == "service") {
        return DeviceError("policy_denied", "Scheduled intents must launch an activity on a virtual display.")
    }
    return DeviceError("invalid_arguments", "Intent mode must be activity, broadcast, or service.")
}
