package com.zoffl.mybot.gateway.device

import com.zoffl.mybot.gateway.schedule.ScheduleAccess
import com.zoffl.mybot.gateway.schedule.TaskAction
import com.zoffl.mybot.gateway.schedule.TaskRun
import com.zoffl.mybot.gateway.schedule.TaskSchedule
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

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

@Serializable(with = ExplicitStringSerializer::class)
private data class ExplicitString(val value: String)

@Serializable(with = ExplicitBooleanSerializer::class)
private data class ExplicitBoolean(val value: Boolean)

@Serializable(with = ExplicitIntSerializer::class)
private data class ExplicitInt(val value: Int)

@Serializable(with = ExplicitLongSerializer::class)
private data class ExplicitLong(val value: Long)

@Serializable(with = ExplicitFloatSerializer::class)
private data class ExplicitFloat(val value: Float)

@Serializable(with = ExplicitStringListSerializer::class)
private data class ExplicitStringList(val value: List<String>)

@Serializable(with = ExplicitExtrasSerializer::class)
private data class ExplicitExtras(val value: Map<String, IntentExtraValue>)

private val ABSENT_STRING = ExplicitString("")
private val ABSENT_BOOLEAN = ExplicitBoolean(false)
private val ABSENT_INT = ExplicitInt(0)
private val ABSENT_LONG = ExplicitLong(0L)
private val ABSENT_FLOAT = ExplicitFloat(0f)
private val ABSENT_STRING_LIST = ExplicitStringList(emptyList())
private val ABSENT_EXTRAS = ExplicitExtras(emptyMap())

private fun ExplicitString.orNull(): String? = if (this === ABSENT_STRING) null else value
private fun ExplicitBoolean.orNull(): Boolean? = if (this === ABSENT_BOOLEAN) null else value
private fun ExplicitInt.orNull(): Int? = if (this === ABSENT_INT) null else value
private fun ExplicitLong.orNull(): Long? = if (this === ABSENT_LONG) null else value
private fun ExplicitFloat.orNull(): Float? = if (this === ABSENT_FLOAT) null else value
private fun ExplicitStringList.orNull(): List<String>? = if (this === ABSENT_STRING_LIST) null else value
private fun ExplicitExtras.orNull(): Map<String, IntentExtraValue>? = if (this === ABSENT_EXTRAS) null else value

private object ExplicitStringSerializer : KSerializer<ExplicitString> {
    override val descriptor = PrimitiveSerialDescriptor("ExplicitString", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: ExplicitString) = encoder.encodeString(value.value)
    override fun deserialize(decoder: Decoder): ExplicitString = ExplicitString(decoder.decodeString())
}

private object ExplicitBooleanSerializer : KSerializer<ExplicitBoolean> {
    override val descriptor = PrimitiveSerialDescriptor("ExplicitBoolean", PrimitiveKind.BOOLEAN)
    override fun serialize(encoder: Encoder, value: ExplicitBoolean) = encoder.encodeBoolean(value.value)
    override fun deserialize(decoder: Decoder): ExplicitBoolean = ExplicitBoolean(decoder.decodeBoolean())
}

private object ExplicitIntSerializer : KSerializer<ExplicitInt> {
    override val descriptor = PrimitiveSerialDescriptor("ExplicitInt", PrimitiveKind.INT)
    override fun serialize(encoder: Encoder, value: ExplicitInt) = encoder.encodeInt(value.value)
    override fun deserialize(decoder: Decoder): ExplicitInt = ExplicitInt(decoder.decodeInt())
}

private object ExplicitLongSerializer : KSerializer<ExplicitLong> {
    override val descriptor = PrimitiveSerialDescriptor("ExplicitLong", PrimitiveKind.LONG)
    override fun serialize(encoder: Encoder, value: ExplicitLong) = encoder.encodeLong(value.value)
    override fun deserialize(decoder: Decoder): ExplicitLong = ExplicitLong(decoder.decodeLong())
}

private object ExplicitFloatSerializer : KSerializer<ExplicitFloat> {
    override val descriptor = PrimitiveSerialDescriptor("ExplicitFloat", PrimitiveKind.FLOAT)
    override fun serialize(encoder: Encoder, value: ExplicitFloat) = encoder.encodeFloat(value.value)
    override fun deserialize(decoder: Decoder): ExplicitFloat = ExplicitFloat(decoder.decodeFloat())
}

private object ExplicitStringListSerializer : KSerializer<ExplicitStringList> {
    private val delegate = ListSerializer(String.serializer())
    override val descriptor = delegate.descriptor
    override fun serialize(encoder: Encoder, value: ExplicitStringList) = encoder.encodeSerializableValue(delegate, value.value)
    override fun deserialize(decoder: Decoder): ExplicitStringList = ExplicitStringList(decoder.decodeSerializableValue(delegate))
}

private object ExplicitExtrasSerializer : KSerializer<ExplicitExtras> {
    private val delegate = MapSerializer(String.serializer(), IntentExtraValueSerializer)
    override val descriptor = delegate.descriptor
    override fun serialize(encoder: Encoder, value: ExplicitExtras) = encoder.encodeSerializableValue(delegate, value.value)
    override fun deserialize(decoder: Decoder): ExplicitExtras = ExplicitExtras(decoder.decodeSerializableValue(delegate))
}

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

@Serializable
private data class WireBatchActionHeader(
    val command: ExplicitString = ABSENT_STRING,
    val timeoutMs: ExplicitLong = ABSENT_LONG,
)

@Serializable
private data class WireHiddenFlagArgs(
    val hidden: ExplicitBoolean = ABSENT_BOOLEAN,
)

@Serializable
private data class WireTapRequestArgs(
    val x: ExplicitFloat = ABSENT_FLOAT,
    val y: ExplicitFloat = ABSENT_FLOAT,
    val screenshotId: ExplicitString = ABSENT_STRING,
    val durationMs: ExplicitInt = ABSENT_INT,
)

@Serializable
private data class WireSwipeRequestArgs(
    val x1: ExplicitFloat = ABSENT_FLOAT,
    val y1: ExplicitFloat = ABSENT_FLOAT,
    val x2: ExplicitFloat = ABSENT_FLOAT,
    val y2: ExplicitFloat = ABSENT_FLOAT,
    val screenshotId: ExplicitString = ABSENT_STRING,
    val durationMs: ExplicitInt = ABSENT_INT,
)

@Serializable
private data class WireTypeRequestArgs(
    val value: ExplicitString = ABSENT_STRING,
)

@Serializable
private data class WirePressRequestArgs(
    val action: ExplicitString = ABSENT_STRING,
)

@Serializable
private data class WireWaitRequestArgs(
    val idle: ExplicitBoolean = ABSENT_BOOLEAN,
    val quietMs: ExplicitInt = ABSENT_INT,
)

@Serializable
private data class WireStrictIntentArgs(
    val uri: ExplicitString = ABSENT_STRING,
    val action: ExplicitString = ABSENT_STRING,
    val data: ExplicitString = ABSENT_STRING,
    val type: ExplicitString = ABSENT_STRING,
    @SerialName("package") val packageName: ExplicitString = ABSENT_STRING,
    val component: ExplicitString = ABSENT_STRING,
    val categories: ExplicitStringList = ABSENT_STRING_LIST,
    val extras: ExplicitExtras = ABSENT_EXTRAS,
)

@Serializable
private data class WireDeviceSuccessResponse(
    val id: String,
    val ok: Boolean = true,
    val result: WireDeviceResult,
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
private data class WireDeviceErrorBody(
    val code: String,
    val message: String,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val details: WireScheduleAccess? = null,
)

@Serializable
private data class WireDeviceErrorResponse(
    val id: String,
    val ok: Boolean = false,
    val error: WireDeviceErrorBody,
)

@Serializable(with = WireDeviceResultSerializer::class)
private sealed interface WireDeviceResult

@Serializable
private data class WireAppLauncherResponse(val name: String, val component: String)

@Serializable
private data class WireAppResponse(
    val name: String,
    @SerialName("package") val packageName: String,
    val launchers: List<WireAppLauncherResponse>,
)

@Serializable
private data class WireAppsResult(val apps: List<WireAppResponse>) : WireDeviceResult

@OptIn(ExperimentalSerializationApi::class)
@Serializable
private data class WireSearchConfigResult(
    val engine: String,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val apiKey: String? = null,
) : WireDeviceResult

@Serializable
private data class WirePostedResult(val posted: Boolean = true) : WireDeviceResult

@Serializable
private data class WireProjectEntry(val id: String, val name: String, val folder: String, val cwd: String)

@Serializable
private data class WireProjectsResult(val projects: List<WireProjectEntry>) : WireDeviceResult

@Serializable
private data class WireProjectCreatedResult(val project: WireProjectEntry) : WireDeviceResult

@Serializable
private data class WireProjectDeletedResult(val deleted: Boolean = true, val id: String) : WireDeviceResult

@Serializable
private data class WireSettingsIntent(val action: String, val data: String)

@Serializable
private data class WireScheduleAccess(
    val exactAlarmsAllowed: Boolean,
    val notificationsAllowed: Boolean,
    val settingsIntent: WireSettingsIntent,
) : WireDeviceResult

@Serializable
private data class WireTaskRunEntry(
    val due: String,
    val startedAt: String,
    val status: String,
    val finishedAt: String?,
    val output: String?,
    val error: String?,
)

@Serializable(with = WireTaskScheduleSerializer::class)
private sealed interface WireTaskScheduleEntry

@Serializable
private data class WireAtScheduleEntry(val type: String = "at", val at: String) : WireTaskScheduleEntry

@Serializable
private data class WireCronScheduleEntry(val type: String = "cron", val cron: String, val timezone: String) : WireTaskScheduleEntry

private object WireTaskScheduleSerializer : KSerializer<WireTaskScheduleEntry> {
    override val descriptor = PrimitiveSerialDescriptor("WireTaskScheduleEntry", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: WireTaskScheduleEntry) = when (value) {
        is WireAtScheduleEntry -> encoder.encodeSerializableValue(WireAtScheduleEntry.serializer(), value)
        is WireCronScheduleEntry -> encoder.encodeSerializableValue(WireCronScheduleEntry.serializer(), value)
    }
    override fun deserialize(decoder: Decoder): WireTaskScheduleEntry = WireAtScheduleEntry(at = "")
}

@Serializable(with = WireTaskActionSerializer::class)
private sealed interface WireTaskActionEntry

@Serializable
private data class WirePiActionEntry(val type: String = "pi", val prompt: String) : WireTaskActionEntry

@Serializable
private data class WireShellActionEntry(val type: String = "shell", val command: String) : WireTaskActionEntry

@Serializable
private data class WireIntentActionEntry(val type: String = "intent", val intent: WireIntentSpec) : WireTaskActionEntry

private object WireTaskActionSerializer : KSerializer<WireTaskActionEntry> {
    override val descriptor = PrimitiveSerialDescriptor("WireTaskActionEntry", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: WireTaskActionEntry) = when (value) {
        is WirePiActionEntry -> encoder.encodeSerializableValue(WirePiActionEntry.serializer(), value)
        is WireShellActionEntry -> encoder.encodeSerializableValue(WireShellActionEntry.serializer(), value)
        is WireIntentActionEntry -> encoder.encodeSerializableValue(WireIntentActionEntry.serializer(), value)
    }
    override fun deserialize(decoder: Decoder): WireTaskActionEntry = WirePiActionEntry(prompt = "")
}

@Serializable
private data class WireTaskEntry(
    val id: String,
    val name: String?,
    val schedule: WireTaskScheduleEntry,
    val action: WireTaskActionEntry,
    val cwd: String,
    val timeoutSeconds: Long,
    val status: String,
    val nextRunAt: String?,
    val lastRun: WireTaskRunEntry?,
    val priorRuns: List<WireTaskRunEntry>,
)

@Serializable
private data class WireScheduleListResult(val tasks: List<WireTaskEntry>, val exactAlarmsAllowed: Boolean) : WireDeviceResult

@Serializable
private data class WireScheduleAddedResult(val task: WireTaskEntry) : WireDeviceResult

@Serializable
private data class WireScheduleDeletedResult(val deleted: Boolean = true, val id: String) : WireDeviceResult

@Serializable
private data class WireScheduleCancelledResult(val cancelled: Boolean = true, val id: String) : WireDeviceResult

@Serializable
private data class WireStatusResult(val connected: Boolean, val active: Boolean, val owned: Boolean, val stopped: Boolean) : WireDeviceResult

@Serializable
private data class WireReleasedResult(val released: Boolean = true) : WireDeviceResult

@OptIn(ExperimentalSerializationApi::class)
@Serializable
private data class WireLaunchedResult(
    val hidden: Boolean,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val displayId: Int? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val taskId: Int? = null,
) : WireDeviceResult

@Serializable
private data class WireCapturedResult(
    val screenshotId: String,
    val displayId: Int,
    val rotation: Int,
    val path: String,
    val width: Int,
    val height: Int,
    val screenWidth: Int,
    val screenHeight: Int,
    val scaleX: Double,
    val scaleY: Double,
) : WireDeviceResult

@Serializable
private data class WireWaitIdleResult(val idle: Boolean = true) : WireDeviceResult

@OptIn(ExperimentalSerializationApi::class)
@Serializable
private data class WireCompletedResult(@EncodeDefault(EncodeDefault.Mode.NEVER) val unused: Unit? = null) : WireDeviceResult

@Serializable
private data class WireBatchStepEntry(val command: String, val result: WireDeviceResult)

@Serializable
private data class WireBatchResults(val results: List<WireBatchStepEntry>) : WireDeviceResult

private object WireDeviceResultSerializer : KSerializer<WireDeviceResult> {
    override val descriptor = PrimitiveSerialDescriptor("WireDeviceResult", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: WireDeviceResult) = when (value) {
        is WireAppsResult -> encoder.encodeSerializableValue(WireAppsResult.serializer(), value)
        is WireSearchConfigResult -> encoder.encodeSerializableValue(WireSearchConfigResult.serializer(), value)
        is WirePostedResult -> encoder.encodeSerializableValue(WirePostedResult.serializer(), value)
        is WireProjectsResult -> encoder.encodeSerializableValue(WireProjectsResult.serializer(), value)
        is WireProjectCreatedResult -> encoder.encodeSerializableValue(WireProjectCreatedResult.serializer(), value)
        is WireProjectDeletedResult -> encoder.encodeSerializableValue(WireProjectDeletedResult.serializer(), value)
        is WireScheduleAccess -> encoder.encodeSerializableValue(WireScheduleAccess.serializer(), value)
        is WireScheduleListResult -> encoder.encodeSerializableValue(WireScheduleListResult.serializer(), value)
        is WireScheduleAddedResult -> encoder.encodeSerializableValue(WireScheduleAddedResult.serializer(), value)
        is WireScheduleDeletedResult -> encoder.encodeSerializableValue(WireScheduleDeletedResult.serializer(), value)
        is WireScheduleCancelledResult -> encoder.encodeSerializableValue(WireScheduleCancelledResult.serializer(), value)
        is WireStatusResult -> encoder.encodeSerializableValue(WireStatusResult.serializer(), value)
        is WireReleasedResult -> encoder.encodeSerializableValue(WireReleasedResult.serializer(), value)
        is WireLaunchedResult -> encoder.encodeSerializableValue(WireLaunchedResult.serializer(), value)
        is WireCapturedResult -> encoder.encodeSerializableValue(WireCapturedResult.serializer(), value)
        is WireWaitIdleResult -> encoder.encodeSerializableValue(WireWaitIdleResult.serializer(), value)
        is WireCompletedResult -> encoder.encodeSerializableValue(WireCompletedResult.serializer(), value)
        is WireBatchResults -> encoder.encodeSerializableValue(WireBatchResults.serializer(), value)
    }
    override fun deserialize(decoder: Decoder): WireDeviceResult = WireCompletedResult()
}

private val knownCommands = setOf("apps", "search-config", "batch", "projects", "schedule", "notification", "status", "type", "editor-action", "tap", "long-press", "swipe", "press", "intent", "wait", "screenshot", "release")
private val selectorFields = setOf("ref", "text", "description", "resourceId", "until")

fun decodeDeviceRequest(source: String, deferAuthorizedErrors: Boolean = false): Result<IncomingDeviceRequest, DeviceWireError> {
    val raw = captureResult({ DeviceWireError("", DeviceError("invalid_request", it.message ?: "Invalid request.")) }) {
        appJson.decodeFromString<WireDeviceRequestHeader>(source)
    }.getOrElse { return Result.Failure(it) }
    val argsJson = extractTopLevelJsonField(source, "args") ?: "{}"
    if (topLevelJsonKeys(argsJson) == null) {
        return Result.Failure(DeviceWireError("", DeviceError("invalid_request", "Invalid request.")))
    }
    if (extractTopLevelJsonField(source, "timeoutMs")?.startsWith('"') == true) {
        return Result.Failure(DeviceWireError(raw.id, DeviceError("invalid_request", "timeoutMs must be an integer.")))
    }
    val timeoutMs = raw.timeoutMs.orNull() ?: 10_000L
    val invalid = when {
        raw.id.length !in 1..128 || raw.owner.length !in 1..128 -> "Invalid request identity."
        timeoutMs !in 1..120_000 -> "timeoutMs must be between 1 and 120000."
        raw.command !in knownCommands -> "Unknown device command."
        else -> null
    }
    if (invalid != null) return Result.Failure(DeviceWireError(raw.id, DeviceError("invalid_request", invalid)))
    val operation = parseOperation(raw.command, argsJson, timeoutMs, deferAuthorizedErrors)
        .getOrElse { return Result.Failure(DeviceWireError(raw.id, it)) }
    return Result.Success(IncomingDeviceRequest(raw.id, raw.owner, timeoutMs, operation))
}

fun encodeDeviceResponse(id: String, result: Result<DeviceResult, DeviceError>): String = when (result) {
    is Result.Success -> appJson.encodeToString(WireDeviceSuccessResponse(id = id, result = toWireResult(result.value)))
    is Result.Failure -> appJson.encodeToString(
        WireDeviceErrorResponse(
            id = id,
            error = WireDeviceErrorBody(
                code = result.error.code,
                message = result.error.message,
                details = result.error.access?.let(::toWireScheduleAccess),
            ),
        ),
    )
}

private fun authorizedOperation(
    parsed: Result<IncomingDeviceOperation.Authorized, DeviceError>,
    deferErrors: Boolean,
): Result<IncomingDeviceOperation, DeviceError> = when (parsed) {
    is Result.Success -> Result.Success(parsed.value)
    is Result.Failure -> if (deferErrors) Result.Success(IncomingDeviceOperation.InvalidAuthorized(parsed.error)) else parsed
}

private fun parseOperation(
    command: String,
    argsJson: String,
    timeoutMs: Long,
    deferAuthorizedErrors: Boolean,
): Result<IncomingDeviceOperation, DeviceError> = when (command) {
    "apps" -> authorizedOperation(parseApps(argsJson), deferAuthorizedErrors)
    "search-config" -> authorizedOperation(
        if (topLevelJsonKeys(argsJson).orEmpty().isNotEmpty()) invalid("Search settings do not accept arguments.")
        else Result.Success(IncomingDeviceOperation.SearchConfig),
        deferAuthorizedErrors,
    )
    "notification" -> authorizedOperation(parseNotification(argsJson), deferAuthorizedErrors)
    "projects" -> authorizedOperation(parseProjectOp(argsJson), deferAuthorizedErrors)
    "schedule" -> authorizedOperation(parseScheduleOp(argsJson), deferAuthorizedErrors)
    "status" -> Result.Success(IncomingDeviceOperation.Status)
    "release" -> Result.Success(IncomingDeviceOperation.Release)
    "batch" -> parseBatch(argsJson, timeoutMs)
    else -> parseControl(command, argsJson).let { r ->
        when (r) {
            is Result.Failure -> r
            is Result.Success -> Result.Success(IncomingDeviceOperation.Control(r.value.first, r.value.second))
        }
    }
}

private fun parseApps(argsJson: String): Result<IncomingDeviceOperation.Authorized, DeviceError> {
    rejectQuotedField(argsJson, "limit").getOrElse { return Result.Failure(it) }
    val args = captureResult({ DeviceError("invalid_arguments", "Invalid apps arguments.") }) {
        appJson.decodeFromString<WireAppsRequestArgs>(argsJson)
    }.getOrElse { return Result.Failure(it) }
    val limit = args.limit.orNull()
    if (limit != null && limit !in 1..200) return invalid("Invalid limit")
    return Result.Success(IncomingDeviceOperation.Apps(args.query.orNull(), limit))
}

private fun parseNotification(argsJson: String): Result<IncomingDeviceOperation.Authorized, DeviceError> {
    val args = captureResult({ DeviceError("invalid_argument", "Notification arguments must be nonempty strings.") }) {
        appJson.decodeFromString<WireNotificationRequestArgs>(argsJson)
    }.getOrElse { return Result.Failure(it) }
    val bot = if ("bot" in topLevelJsonKeys(argsJson).orEmpty()) {
        args.bot.orNull()?.takeIf { it.isNotBlank() } ?: return Result.Failure(DeviceError("invalid_argument", "bot must be a nonempty string."))
    } else null
    val title = args.title.orNull()?.takeIf { it.isNotBlank() } ?: return Result.Failure(DeviceError("invalid_argument", "title must be a nonempty string."))
    val body = args.body.orNull()?.takeIf { it.isNotBlank() } ?: return Result.Failure(DeviceError("invalid_argument", "body must be a nonempty string."))
    return Result.Success(IncomingDeviceOperation.Notification(title, body, bot))
}

private fun parseProjectOp(argsJson: String): Result<IncomingDeviceOperation.Authorized, DeviceError> {
    val args = captureResult({ DeviceError("invalid_arguments", "Invalid project arguments.") }) {
        appJson.decodeFromString<WireProjectRequestArgs>(argsJson)
    }.getOrElse { return Result.Failure(it) }
    return when (args.operation.orNull() ?: return invalid("operation must be a string.")) {
        "list" -> Result.Success(IncomingDeviceOperation.ListProjects)
        "create" -> {
            val name = args.name.orNull() ?: return invalid("name must be a string.")
            val folder = args.folder.orNull() ?: return invalid("folder must be a string.")
            Result.Success(IncomingDeviceOperation.CreateProject(name, folder))
        }
        "delete" -> Result.Success(IncomingDeviceOperation.DeleteProject(args.id.orNull() ?: return invalid("id must be a string.")))
        else -> invalid("Unknown project operation.")
    }
}

private fun parseScheduleOp(argsJson: String): Result<IncomingDeviceOperation.Authorized, DeviceError> {
    val args = captureResult({ DeviceError("invalid_arguments", "Invalid schedule arguments.") }) {
        appJson.decodeFromString<WireScheduleOpArgs>(argsJson)
    }.getOrElse { return Result.Failure(it) }
    return when (val op = args.operation.orNull()) {
        "status" -> Result.Success(IncomingDeviceOperation.ScheduleStatus)
        "list" -> Result.Success(IncomingDeviceOperation.ScheduleList)
        "cancel", "delete" -> {
            val ref = args.id.orNull() ?: return invalid("id is required.")
            Result.Success(if (op == "delete") IncomingDeviceOperation.ScheduleDelete(ref) else IncomingDeviceOperation.ScheduleCancel(ref))
        }
        "add" -> Result.Success(IncomingDeviceOperation.ScheduleAdd(parseScheduleAdd(argsJson)))
        else -> invalid("Unknown schedule operation.")
    }
}

private fun parseScheduleAdd(argsJson: String): Result<IncomingDeviceOperation.ScheduleAddArgs, DeviceError> {
    rejectQuotedField(argsJson, "timeoutSeconds").getOrElse { return Result.Failure(it) }
    val args = captureResult({ DeviceError("invalid_arguments", "Invalid schedule arguments.") }) {
        appJson.decodeFromString<WireScheduleAddRequestArgs>(argsJson)
    }.getOrElse { return Result.Failure(it) }
    val cwd = args.cwd.orNull() ?: return invalid("cwd is required.")
    val timeout = args.timeoutSeconds.orNull() ?: 300L
    val actionJson = extractTopLevelJsonField(argsJson, "action") ?: return invalid("action is required.")
    if (topLevelJsonKeys(actionJson) == null) return invalid("action is required.")
    val action = parseTaskAction(actionJson).getOrElse { return Result.Failure(it) }
    return Result.Success(IncomingDeviceOperation.ScheduleAddArgs(cwd, args.at.orNull(), args.cron.orNull(), args.timezone.orNull(), action, timeout, args.name.orNull()))
}

private fun parseTaskAction(actionJson: String): Result<TaskAction, DeviceError> {
    val header = captureResult({ DeviceError("invalid_arguments", "Invalid schedule action.") }) {
        appJson.decodeFromString<WireTaskActionHeader>(actionJson)
    }.getOrElse { return Result.Failure(it) }
    return when (header.type.orNull()) {
        "pi" -> header.prompt.orNull()?.let { Result.Success(TaskAction.Pi(it)) } ?: invalid("prompt is required.")
        "shell" -> header.command.orNull()?.let { Result.Success(TaskAction.Shell(it)) } ?: invalid("command is required.")
        "intent" -> {
            val intentJson = extractTopLevelJsonField(actionJson, "intent") ?: return invalid("intent is required.")
            val intentKeys = topLevelJsonKeys(intentJson) ?: return invalid("intent is required.")
            rejectQuotedField(intentJson, "hidden").getOrElse { return Result.Failure(it) }
            val meta = captureResult({ DeviceError("invalid_arguments", "Invalid intent arguments.") }) {
                appJson.decodeFromString<WireScheduleIntentMeta>(intentJson)
            }.getOrElse { return Result.Failure(it) }
            when (meta.mode.orNull() ?: "activity") {
                "activity" -> {}
                "broadcast", "service" -> return Result.Failure(DeviceError("policy_denied", "Scheduled intents must launch an activity on a virtual display."))
                else -> return invalid("Intent mode must be activity, broadcast, or service.")
            }
            if (meta.hidden.orNull() == false) return Result.Failure(DeviceError("policy_denied", "This conversation can only control an app on a virtual display."))
            if (selectorFields.any(intentKeys::contains)) {
                return Result.Failure(DeviceError("disabled", "Selectors are disabled. Use the phone screenshot tool."))
            }
            val spec = decodeIntentSpecJson(intentJson).getOrElse { return Result.Failure(it) }
            Result.Success(TaskAction.AndroidIntent(spec))
        }
        else -> invalid("Invalid schedule action.")
    }
}

private fun parseBatch(argsJson: String, batchTimeout: Long): Result<IncomingDeviceOperation, DeviceError> {
    val actionsJson = extractTopLevelJsonField(argsJson, "actions") ?: return invalid("batch requires an actions array.")
    val actions = extractJsonArrayElements(actionsJson) ?: return invalid("batch requires an actions array.")
    if (actions.size !in 1..22) return invalid("A batch requires between 1 and 22 actions.")
    var duration = 0L
    val steps = actions.map { entry ->
        if (topLevelJsonKeys(entry) == null) return invalid("Each batch action must be an object.")
        rejectQuotedField(entry, "timeoutMs").getOrElse { return Result.Failure(it) }
        val header = captureResult({ DeviceError("invalid_arguments", "Invalid batch action.") }) {
            appJson.decodeFromString<WireBatchActionHeader>(entry)
        }.getOrElse { return Result.Failure(it) }
        val command = header.command.orNull() ?: return invalid("Each batch action requires a command.")
        val subArgs = extractTopLevelJsonField(entry, "args") ?: "{}"
        if (topLevelJsonKeys(subArgs) == null) return invalid("Action args must be an object.")
        val timeout = header.timeoutMs.orNull() ?: 10_000L
        if (timeout !in 1..120_000) return invalid("Action timeoutMs must be between 1 and 120000.")
        duration += timeout
        if (duration > batchTimeout) return invalid("Batch action timeouts exceed the batch timeout.")
        val parsed = parseControl(command, subArgs).getOrElse { return Result.Failure(it) }
        BatchStep(parsed.first, parsed.second, timeout)
    }
    return Result.Success(IncomingDeviceOperation.Batch(steps))
}

private fun parseControl(command: String, argsJson: String): Result<Pair<ControlStep, Boolean?>, DeviceError> {
    val keys = topLevelJsonKeys(argsJson) ?: return invalid("Invalid arguments.")
    if (selectorFields.any(keys::contains)) {
        return Result.Failure(DeviceError("disabled", "Selectors are disabled. Use the phone screenshot tool."))
    }
    rejectQuotedField(argsJson, "hidden").getOrElse { return Result.Failure(it) }
    val hidden = captureResult({ DeviceError("invalid_arguments", "hidden must be a boolean") }) {
        appJson.decodeFromString<WireHiddenFlagArgs>(argsJson).hidden.orNull()
    }.getOrElse { return Result.Failure(it) }
    val step: ControlStep = when (command) {
        "intent" -> ControlStep.LaunchIntent(decodeIntentSpecJson(argsJson).getOrElse { return Result.Failure(it) })
        "screenshot" -> ControlStep.Screenshot
        "tap", "long-press" -> parseTapStep(command, argsJson).getOrElse { return Result.Failure(it) }
        "swipe" -> parseSwipeStep(argsJson).getOrElse { return Result.Failure(it) }
        "type" -> {
            val args = captureResult({ DeviceError("invalid_arguments", "value must be a string.") }) {
                appJson.decodeFromString<WireTypeRequestArgs>(argsJson)
            }.getOrElse { return Result.Failure(it) }
            ControlStep.TypeText(args.value.orNull() ?: return invalid("type requires value"))
        }
        "editor-action" -> if ("action" in keys) return invalid("editor-action invokes the element's current IME action") else ControlStep.EditorAction
        "press" -> {
            val args = captureResult({ DeviceError("invalid_arguments", "action must be a string.") }) {
                appJson.decodeFromString<WirePressRequestArgs>(argsJson)
            }.getOrElse { return Result.Failure(it) }
            ControlStep.Press(args.action.orNull() ?: return invalid("press requires action"))
        }
        "wait" -> parseWaitStep(argsJson).getOrElse { return Result.Failure(it) }
        else -> return Result.Failure(DeviceError("unknown_command", "Unknown device command $command"))
    }
    return Result.Success(step to hidden)
}

private fun parseTapStep(command: String, argsJson: String): Result<ControlStep, DeviceError> {
    rejectQuotedField(argsJson, "x", "y", "durationMs").getOrElse { return Result.Failure(it) }
    val args = captureResult({ DeviceError("invalid_arguments", "Invalid gesture arguments.") }) {
        appJson.decodeFromString<WireTapRequestArgs>(argsJson)
    }.getOrElse { return Result.Failure(it) }
    val x = validateCoord(args.x.orNull(), "x").getOrElse { return Result.Failure(it) }
    val y = validateCoord(args.y.orNull(), "y").getOrElse { return Result.Failure(it) }
    val dur = args.durationMs.orNull()
    if (dur != null && dur !in 1..5000) return invalid("Invalid durationMs")
    return Result.Success(
        if (command == "tap") ControlStep.Tap(x, y, args.screenshotId.orNull(), dur)
        else ControlStep.LongPress(x, y, args.screenshotId.orNull(), dur),
    )
}

private fun parseSwipeStep(argsJson: String): Result<ControlStep, DeviceError> {
    rejectQuotedField(argsJson, "x1", "y1", "x2", "y2", "durationMs").getOrElse { return Result.Failure(it) }
    val args = captureResult({ DeviceError("invalid_arguments", "Invalid swipe arguments.") }) {
        appJson.decodeFromString<WireSwipeRequestArgs>(argsJson)
    }.getOrElse { return Result.Failure(it) }
    val x1 = validateCoord(args.x1.orNull(), "x1").getOrElse { return Result.Failure(it) }
    val y1 = validateCoord(args.y1.orNull(), "y1").getOrElse { return Result.Failure(it) }
    val x2 = validateCoord(args.x2.orNull(), "x2").getOrElse { return Result.Failure(it) }
    val y2 = validateCoord(args.y2.orNull(), "y2").getOrElse { return Result.Failure(it) }
    val dur = args.durationMs.orNull()
    if (dur != null && dur !in 1..5000) return invalid("Invalid durationMs")
    return Result.Success(ControlStep.Swipe(x1, y1, x2, y2, args.screenshotId.orNull(), dur))
}

private fun parseWaitStep(argsJson: String): Result<ControlStep, DeviceError> {
    rejectQuotedField(argsJson, "idle", "quietMs").getOrElse { return Result.Failure(it) }
    val args = captureResult({ DeviceError("invalid_arguments", "Invalid wait arguments.") }) {
        appJson.decodeFromString<WireWaitRequestArgs>(argsJson)
    }.getOrElse { return Result.Failure(it) }
    if (args.idle.orNull() != true) return Result.Failure(DeviceError("disabled", "Only idle waits are available"))
    val quietMs = args.quietMs.orNull() ?: 500
    if (quietMs !in 50..10000) return invalid("Invalid quietMs")
    return Result.Success(ControlStep.Wait(quietMs))
}

private fun decodeIntentSpecJson(argsJson: String): Result<IntentLaunchSpec, DeviceError> {
    val tagged = tagIntentExtrasJson(argsJson)
    val wire = captureResult({ DeviceError("invalid_arguments", "Invalid intent arguments.") }) {
        appJson.decodeFromString<WireStrictIntentArgs>(tagged)
    }.getOrElse { return Result.Failure(it) }
    return fromWireIntentSpec(
        WireIntentSpec(
            uri = wire.uri.orNull(),
            action = wire.action.orNull(),
            data = wire.data.orNull(),
            type = wire.type.orNull(),
            packageName = wire.packageName.orNull(),
            component = wire.component.orNull(),
            categories = wire.categories.orNull(),
            extras = wire.extras.orNull(),
        ),
    )
}

private fun toWireResult(result: DeviceResult): WireDeviceResult = when (result) {
    is DeviceResult.Apps -> WireAppsResult(
        result.apps.map { app ->
            WireAppResponse(app.name, app.packageName, app.launchers.map { WireAppLauncherResponse(it.name, it.component) })
        },
    )
    is DeviceResult.SearchConfig -> WireSearchConfigResult(result.engine, result.apiKey)
    DeviceResult.Posted -> WirePostedResult()
    is DeviceResult.Projects -> WireProjectsResult(result.projects.map(::toWireProject))
    is DeviceResult.ProjectCreated -> WireProjectCreatedResult(toWireProject(result.project))
    is DeviceResult.ProjectDeleted -> WireProjectDeletedResult(id = result.id)
    is DeviceResult.ScheduleAccessResult -> toWireScheduleAccess(result.access)
    is DeviceResult.ScheduleListResult -> WireScheduleListResult(result.tasks.map(::toWireTask), result.exactAlarmsAllowed)
    is DeviceResult.ScheduleAdded -> WireScheduleAddedResult(toWireTask(result.task))
    is DeviceResult.ScheduleRemoved -> if (result.deleted) WireScheduleDeletedResult(id = result.id) else WireScheduleCancelledResult(id = result.id)
    is DeviceResult.Status -> WireStatusResult(result.connected, result.active, result.owned, result.stopped)
    DeviceResult.Released -> WireReleasedResult()
    is DeviceResult.Launched -> WireLaunchedResult(result.result.hidden, result.result.displayId, result.result.taskId)
    is DeviceResult.Captured -> {
        val r = result.result
        WireCapturedResult(r.screenshotId, r.displayId, r.rotation, r.path, r.width, r.height, r.screenWidth, r.screenHeight, r.scaleX, r.scaleY)
    }
    DeviceResult.WaitIdle -> WireWaitIdleResult()
    DeviceResult.Completed -> WireCompletedResult()
    is DeviceResult.BatchResults -> WireBatchResults(result.entries.map { WireBatchStepEntry(it.command, toWireResult(it.result)) })
}

private fun toWireProject(item: DeviceProjectItem) = WireProjectEntry(item.id, item.name, item.folder, item.cwd)

private fun toWireScheduleAccess(access: ScheduleAccess) = WireScheduleAccess(
    exactAlarmsAllowed = access.exactAlarmsAllowed,
    notificationsAllowed = access.notificationsAllowed,
    settingsIntent = WireSettingsIntent(access.settingsAction, access.settingsData),
)

private fun toWireTask(task: DeviceTaskItem) = WireTaskEntry(
    id = task.id,
    name = task.name,
    schedule = when (val s = task.schedule) {
        is TaskSchedule.At -> WireAtScheduleEntry(at = s.at)
        is TaskSchedule.Cron -> WireCronScheduleEntry(cron = s.cron, timezone = s.timezone)
    },
    action = when (val a = task.action) {
        is TaskAction.Pi -> WirePiActionEntry(prompt = a.prompt)
        is TaskAction.Shell -> WireShellActionEntry(command = a.command)
        is TaskAction.AndroidIntent -> WireIntentActionEntry(intent = toWireIntentSpec(a.intent, mode = "activity"))
    },
    cwd = task.cwd,
    timeoutSeconds = task.timeoutSeconds,
    status = task.status,
    nextRunAt = task.nextRunAt,
    lastRun = task.lastRun?.let(::toWireRun),
    priorRuns = task.priorRuns.map(::toWireRun),
)

private fun toWireRun(run: TaskRun) = WireTaskRunEntry(
    due = run.due,
    startedAt = run.startedAt,
    status = run.status,
    finishedAt = run.finishedAt,
    output = run.output,
    error = run.error,
)

private fun rejectQuotedField(objJson: String, vararg keys: String): Result<Unit, DeviceError> {
    for (key in keys) {
        if (extractTopLevelJsonField(objJson, key)?.startsWith('"') == true) return invalid("Invalid $key")
    }
    return Result.Success(Unit)
}

private fun invalid(message: String) = Result.Failure(DeviceError("invalid_arguments", message))

private fun validateCoord(value: Float?, name: String): Result<Float, DeviceError> =
    if (value != null && value.isFinite() && value >= 0f) Result.Success(value) else invalid("Invalid coordinate $name")
