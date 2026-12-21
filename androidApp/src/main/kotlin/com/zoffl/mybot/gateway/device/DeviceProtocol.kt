package com.zoffl.mybot.gateway.device

import com.zoffl.mybot.gateway.schedule.ScheduleAccess
import com.zoffl.mybot.gateway.schedule.TaskAction
import com.zoffl.mybot.gateway.schedule.TaskRun
import com.zoffl.mybot.gateway.schedule.TaskSchedule
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import kotlin.reflect.KClass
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

private val controlStepCommands: Map<KClass<out ControlStep>, String> = mapOf(
    ControlStep.LaunchIntent::class to "intent",
    ControlStep.Screenshot::class to "screenshot",
    ControlStep.Tap::class to "tap",
    ControlStep.LongPress::class to "long-press",
    ControlStep.Swipe::class to "swipe",
    ControlStep.TypeText::class to "type",
    ControlStep.EditorAction::class to "editor-action",
    ControlStep.Press::class to "press",
    ControlStep.Wait::class to "wait",
)

fun controlStepCommand(step: ControlStep): String = controlStepCommands[step::class] ?: ""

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

    private fun encoders(): Map<KClass<out WireDeviceResult>, (Encoder, WireDeviceResult) -> Unit> = mapOf(
        WireAppsResult::class to { e, v -> e.encodeSerializableValue(WireAppsResult.serializer(), v as WireAppsResult) },
        WireSearchConfigResult::class to { e, v -> e.encodeSerializableValue(WireSearchConfigResult.serializer(), v as WireSearchConfigResult) },
        WirePostedResult::class to { e, v -> e.encodeSerializableValue(WirePostedResult.serializer(), v as WirePostedResult) },
        WireProjectsResult::class to { e, v -> e.encodeSerializableValue(WireProjectsResult.serializer(), v as WireProjectsResult) },
        WireProjectCreatedResult::class to { e, v -> e.encodeSerializableValue(WireProjectCreatedResult.serializer(), v as WireProjectCreatedResult) },
        WireProjectDeletedResult::class to { e, v -> e.encodeSerializableValue(WireProjectDeletedResult.serializer(), v as WireProjectDeletedResult) },
        WireScheduleAccess::class to { e, v -> e.encodeSerializableValue(WireScheduleAccess.serializer(), v as WireScheduleAccess) },
        WireScheduleListResult::class to { e, v -> e.encodeSerializableValue(WireScheduleListResult.serializer(), v as WireScheduleListResult) },
        WireScheduleAddedResult::class to { e, v -> e.encodeSerializableValue(WireScheduleAddedResult.serializer(), v as WireScheduleAddedResult) },
        WireScheduleDeletedResult::class to { e, v -> e.encodeSerializableValue(WireScheduleDeletedResult.serializer(), v as WireScheduleDeletedResult) },
        WireScheduleCancelledResult::class to { e, v -> e.encodeSerializableValue(WireScheduleCancelledResult.serializer(), v as WireScheduleCancelledResult) },
        WireStatusResult::class to { e, v -> e.encodeSerializableValue(WireStatusResult.serializer(), v as WireStatusResult) },
        WireReleasedResult::class to { e, v -> e.encodeSerializableValue(WireReleasedResult.serializer(), v as WireReleasedResult) },
        WireLaunchedResult::class to { e, v -> e.encodeSerializableValue(WireLaunchedResult.serializer(), v as WireLaunchedResult) },
        WireCapturedResult::class to { e, v -> e.encodeSerializableValue(WireCapturedResult.serializer(), v as WireCapturedResult) },
        WireWaitIdleResult::class to { e, v -> e.encodeSerializableValue(WireWaitIdleResult.serializer(), v as WireWaitIdleResult) },
        WireCompletedResult::class to { e, v -> e.encodeSerializableValue(WireCompletedResult.serializer(), v as WireCompletedResult) },
        WireBatchResults::class to { e, v -> e.encodeSerializableValue(WireBatchResults.serializer(), v as WireBatchResults) },
    )

    override fun serialize(encoder: Encoder, value: WireDeviceResult) {
        encoders()[value::class]?.invoke(encoder, value)
    }

    override fun deserialize(decoder: Decoder): WireDeviceResult = WireCompletedResult()
}

private val knownCommands = setOf("apps", "search-config", "batch", "projects", "schedule", "notification", "status", "type", "editor-action", "tap", "long-press", "swipe", "press", "intent", "wait", "screenshot", "release")
private val selectorFields = setOf("ref", "text", "description", "resourceId", "until")

private data class ValidatedRequestHeader(
    val id: String,
    val owner: String,
    val command: String,
    val argsJson: String,
    val timeoutMs: Long,
)

private data class ParsedBatchActionHeader(
    val command: String,
    val subArgs: String,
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
    if (isQuotedJsonField(source, "timeoutMs")) {
        return Result.Failure(DeviceWireError(raw.id, DeviceError("invalid_request", "timeoutMs must be an integer.")))
    }
    return Result.Success(raw.timeoutMs.orNull() ?: 10_000L)
}

private fun isValidIdentityLength(value: String): Boolean = value.length in 1..128

private fun hasValidRequestIdentity(raw: WireDeviceRequestHeader): Boolean =
    isValidIdentityLength(raw.id) && isValidIdentityLength(raw.owner)

private fun isValidRequestTimeout(timeoutMs: Long): Boolean = timeoutMs in 1..120_000

private fun validateRequestHeaderMessage(raw: WireDeviceRequestHeader, timeoutMs: Long): String? {
    if (!hasValidRequestIdentity(raw)) return "Invalid request identity."
    if (!isValidRequestTimeout(timeoutMs)) return "timeoutMs must be between 1 and 120000."
    if (raw.command !in knownCommands) return "Unknown device command."
    return null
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

private fun authorizedParsers(): Map<String, (String) -> Result<IncomingDeviceOperation.Authorized, DeviceError>> = mapOf(
    "apps" to ::parseApps,
    "search-config" to ::parseSearchConfig,
    "notification" to ::parseNotification,
    "projects" to ::parseProjectOp,
    "schedule" to ::parseScheduleOp,
)

private fun parseSearchConfig(argsJson: String): Result<IncomingDeviceOperation.Authorized, DeviceError> =
    if (topLevelJsonKeys(argsJson).orEmpty().isNotEmpty()) invalid("Search settings do not accept arguments.")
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
    if (command == "batch") return parseBatch(argsJson, timeoutMs)
    return parseControlOperation(command, argsJson)
}

private fun parseControlOperation(command: String, argsJson: String): Result<IncomingDeviceOperation, DeviceError> =
    when (val r = parseControl(command, argsJson)) {
        is Result.Failure -> r
        is Result.Success -> Result.Success(IncomingDeviceOperation.Control(r.value.first, r.value.second))
    }

private fun parseApps(argsJson: String): Result<IncomingDeviceOperation.Authorized, DeviceError> {
    rejectQuotedField(argsJson, "limit").getOrElse { return Result.Failure(it) }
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
    if (isValidAppsLimit(limit)) Result.Success(limit) else invalid("Invalid limit")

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
    val op = args.operation.orNull() ?: return invalid("operation must be a string.")
    val parser = projectOpParsers()[op] ?: return invalid("Unknown project operation.")
    return parser(args)
}

private fun decodeProjectArgs(argsJson: String): Result<WireProjectRequestArgs, DeviceError> =
    captureResult({ DeviceError("invalid_arguments", "Invalid project arguments.") }) {
        appJson.decodeFromString<WireProjectRequestArgs>(argsJson)
    }

private fun parseCreateProjectOp(args: WireProjectRequestArgs): Result<IncomingDeviceOperation.Authorized, DeviceError> {
    val name = args.name.orNull() ?: return invalid("name must be a string.")
    val folder = args.folder.orNull() ?: return invalid("folder must be a string.")
    return Result.Success(IncomingDeviceOperation.CreateProject(name, folder))
}

private fun parseDeleteProjectOp(args: WireProjectRequestArgs): Result<IncomingDeviceOperation.Authorized, DeviceError> {
    val id = args.id.orNull() ?: return invalid("id must be a string.")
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
    val op = args.operation.orNull() ?: return invalid("Unknown schedule operation.")
    val parser = scheduleOpParsers()[op] ?: return invalid("Unknown schedule operation.")
    return parser(args, argsJson)
}

private fun decodeScheduleOpArgs(argsJson: String): Result<WireScheduleOpArgs, DeviceError> =
    captureResult({ DeviceError("invalid_arguments", "Invalid schedule arguments.") }) {
        appJson.decodeFromString<WireScheduleOpArgs>(argsJson)
    }

private fun parseScheduleCancelOp(args: WireScheduleOpArgs): Result<IncomingDeviceOperation.Authorized, DeviceError> {
    val ref = args.id.orNull() ?: return invalid("id is required.")
    return Result.Success(IncomingDeviceOperation.ScheduleCancel(ref))
}

private fun parseScheduleDeleteOp(args: WireScheduleOpArgs): Result<IncomingDeviceOperation.Authorized, DeviceError> {
    val ref = args.id.orNull() ?: return invalid("id is required.")
    return Result.Success(IncomingDeviceOperation.ScheduleDelete(ref))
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

private fun taskActionParsers(): Map<String, (WireTaskActionHeader, String) -> Result<TaskAction, DeviceError>> = mapOf(
    "pi" to { header, _ -> parsePiTaskAction(header) },
    "shell" to { header, _ -> parseShellTaskAction(header) },
    "intent" to { _, actionJson -> parseIntentTaskAction(actionJson) },
)

private fun parseTaskAction(actionJson: String): Result<TaskAction, DeviceError> {
    val header = decodeTaskActionHeader(actionJson).getOrElse { return Result.Failure(it) }
    val type = header.type.orNull() ?: return invalid("Invalid schedule action.")
    val parser = taskActionParsers()[type] ?: return invalid("Invalid schedule action.")
    return parser(header, actionJson)
}

private fun decodeTaskActionHeader(actionJson: String): Result<WireTaskActionHeader, DeviceError> =
    captureResult({ DeviceError("invalid_arguments", "Invalid schedule action.") }) {
        appJson.decodeFromString<WireTaskActionHeader>(actionJson)
    }

private fun parsePiTaskAction(header: WireTaskActionHeader): Result<TaskAction, DeviceError> {
    val prompt = header.prompt.orNull() ?: return invalid("prompt is required.")
    return Result.Success(TaskAction.Pi(prompt))
}

private fun parseShellTaskAction(header: WireTaskActionHeader): Result<TaskAction, DeviceError> {
    val command = header.command.orNull() ?: return invalid("command is required.")
    return Result.Success(TaskAction.Shell(command))
}

private fun parseIntentTaskAction(actionJson: String): Result<TaskAction, DeviceError> {
    val intentJson = extractScheduledIntentJson(actionJson).getOrElse { return Result.Failure(it) }
    val spec = decodeIntentSpecJson(intentJson).getOrElse { return Result.Failure(it) }
    return Result.Success(TaskAction.AndroidIntent(spec))
}

private fun extractScheduledIntentJson(actionJson: String): Result<String, DeviceError> {
    val intentJson = extractTopLevelJsonField(actionJson, "intent") ?: return invalid("intent is required.")
    val intentKeys = topLevelJsonKeys(intentJson) ?: return invalid("intent is required.")
    validateScheduledIntentMeta(intentJson, intentKeys).getOrElse { return Result.Failure(it) }
    return Result.Success(intentJson)
}

private fun validateScheduledIntentMeta(intentJson: String, intentKeys: Set<String>): Result<Unit, DeviceError> {
    val meta = decodeScheduledIntentMeta(intentJson).getOrElse { return Result.Failure(it) }
    validateScheduledIntentPolicy(meta).getOrElse { return Result.Failure(it) }
    return rejectSelectorFields(intentKeys)
}

private fun decodeScheduledIntentMeta(intentJson: String): Result<WireScheduleIntentMeta, DeviceError> {
    rejectQuotedField(intentJson, "hidden").getOrElse { return Result.Failure(it) }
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

private fun rejectSelectorFields(keys: Set<String>): Result<Unit, DeviceError> {
    if (hasSelectorField(keys)) {
        return Result.Failure(DeviceError("disabled", "Selectors are disabled. Use the phone screenshot tool."))
    }
    return Result.Success(Unit)
}

private fun hasSelectorField(keys: Set<String>): Boolean {
    for (field in selectorFields) {
        if (field in keys) return true
    }
    return false
}

private fun isValidBatchSize(size: Int): Boolean = size in 1..22

private fun parseBatch(argsJson: String, batchTimeout: Long): Result<IncomingDeviceOperation, DeviceError> {
    val actions = extractBatchActions(argsJson).getOrElse { return Result.Failure(it) }
    val steps = parseBatchSteps(actions, batchTimeout).getOrElse { return Result.Failure(it) }
    return Result.Success(IncomingDeviceOperation.Batch(steps))
}

private fun extractBatchActions(argsJson: String): Result<List<String>, DeviceError> {
    val actionsJson = extractTopLevelJsonField(argsJson, "actions") ?: return invalid("batch requires an actions array.")
    val actions = extractJsonArrayElements(actionsJson) ?: return invalid("batch requires an actions array.")
    if (!isValidBatchSize(actions.size)) return invalid("A batch requires between 1 and 22 actions.")
    return Result.Success(actions)
}

private fun parseBatchSteps(actions: List<String>, batchTimeout: Long): Result<List<BatchStep>, DeviceError> {
    var remaining = batchTimeout
    val steps = ArrayList<BatchStep>(actions.size)
    for (entry in actions) {
        val step = parseBatchStep(entry, remaining).getOrElse { return Result.Failure(it) }
        remaining -= step.timeoutMs
        steps.add(step)
    }
    return Result.Success(steps)
}

private fun parseBatchStep(entry: String, remainingTimeout: Long): Result<BatchStep, DeviceError> {
    val header = parseBatchActionHeader(entry).getOrElse { return Result.Failure(it) }
    if (header.timeoutMs > remainingTimeout) return invalid("Batch action timeouts exceed the batch timeout.")
    return buildBatchStep(header)
}

private fun buildBatchStep(header: ParsedBatchActionHeader): Result<BatchStep, DeviceError> {
    val parsed = parseControl(header.command, header.subArgs).getOrElse { return Result.Failure(it) }
    return Result.Success(BatchStep(parsed.first, parsed.second, header.timeoutMs))
}

private fun parseBatchActionHeader(entry: String): Result<ParsedBatchActionHeader, DeviceError> {
    val header = decodeBatchActionHeader(entry).getOrElse { return Result.Failure(it) }
    val command = header.command.orNull() ?: return invalid("Each batch action requires a command.")
    return buildParsedBatchHeader(entry, command, header)
}

private fun buildParsedBatchHeader(
    entry: String,
    command: String,
    header: WireBatchActionHeader,
): Result<ParsedBatchActionHeader, DeviceError> {
    val subArgs = extractBatchActionSubArgs(entry).getOrElse { return Result.Failure(it) }
    val timeout = validateBatchActionTimeout(header).getOrElse { return Result.Failure(it) }
    return Result.Success(ParsedBatchActionHeader(command, subArgs, timeout))
}

private fun decodeBatchActionHeader(entry: String): Result<WireBatchActionHeader, DeviceError> {
    if (topLevelJsonKeys(entry) == null) return invalid("Each batch action must be an object.")
    rejectQuotedField(entry, "timeoutMs").getOrElse { return Result.Failure(it) }
    return captureResult({ DeviceError("invalid_arguments", "Invalid batch action.") }) {
        appJson.decodeFromString<WireBatchActionHeader>(entry)
    }
}

private fun extractBatchActionSubArgs(entry: String): Result<String, DeviceError> {
    val subArgs = extractTopLevelJsonField(entry, "args") ?: "{}"
    if (topLevelJsonKeys(subArgs) == null) return invalid("Action args must be an object.")
    return Result.Success(subArgs)
}

private fun validateBatchActionTimeout(header: WireBatchActionHeader): Result<Long, DeviceError> {
    val timeout = header.timeoutMs.orNull() ?: 10_000L
    if (!isValidRequestTimeout(timeout)) return invalid("Action timeoutMs must be between 1 and 120000.")
    return Result.Success(timeout)
}

private fun controlStepParsers(): Map<String, (String, Set<String>) -> Result<ControlStep, DeviceError>> = mapOf(
    "intent" to { argsJson, _ -> parseIntentControlStep(argsJson) },
    "screenshot" to { _, _ -> Result.Success(ControlStep.Screenshot) },
    "tap" to { argsJson, _ -> parseTapStep("tap", argsJson) },
    "long-press" to { argsJson, _ -> parseTapStep("long-press", argsJson) },
    "swipe" to { argsJson, _ -> parseSwipeStep(argsJson) },
    "type" to { argsJson, _ -> parseTypeStep(argsJson) },
    "editor-action" to { _, keys -> parseEditorActionStep(keys) },
    "press" to { argsJson, _ -> parsePressStep(argsJson) },
    "wait" to { argsJson, _ -> parseWaitStep(argsJson) },
)

private fun parseControl(command: String, argsJson: String): Result<Pair<ControlStep, Boolean?>, DeviceError> {
    val keys = validateControlKeys(argsJson).getOrElse { return Result.Failure(it) }
    val hidden = decodeHiddenFlag(argsJson).getOrElse { return Result.Failure(it) }
    return parseControlStepWithHidden(command, argsJson, keys, hidden)
}

private fun validateControlKeys(argsJson: String): Result<Set<String>, DeviceError> {
    val keys = topLevelJsonKeys(argsJson) ?: return invalid("Invalid arguments.")
    rejectSelectorFields(keys).getOrElse { return Result.Failure(it) }
    return Result.Success(keys)
}

private fun decodeHiddenFlag(argsJson: String): Result<Boolean?, DeviceError> {
    rejectQuotedField(argsJson, "hidden").getOrElse { return Result.Failure(it) }
    return captureResult({ DeviceError("invalid_arguments", "hidden must be a boolean") }) {
        appJson.decodeFromString<WireHiddenFlagArgs>(argsJson).hidden.orNull()
    }
}

private fun parseControlStepWithHidden(
    command: String,
    argsJson: String,
    keys: Set<String>,
    hidden: Boolean?,
): Result<Pair<ControlStep, Boolean?>, DeviceError> {
    val parser = controlStepParsers()[command]
        ?: return Result.Failure(DeviceError("unknown_command", "Unknown device command $command"))
    val step = parser(argsJson, keys).getOrElse { return Result.Failure(it) }
    return Result.Success(step to hidden)
}

private fun parseIntentControlStep(argsJson: String): Result<ControlStep, DeviceError> {
    val spec = decodeIntentSpecJson(argsJson).getOrElse { return Result.Failure(it) }
    return Result.Success(ControlStep.LaunchIntent(spec))
}

private fun parseTypeStep(argsJson: String): Result<ControlStep, DeviceError> {
    val args = captureResult({ DeviceError("invalid_arguments", "value must be a string.") }) {
        appJson.decodeFromString<WireTypeRequestArgs>(argsJson)
    }.getOrElse { return Result.Failure(it) }
    val value = args.value.orNull() ?: return invalid("type requires value")
    return Result.Success(ControlStep.TypeText(value))
}

private fun parseEditorActionStep(keys: Set<String>): Result<ControlStep, DeviceError> =
    if ("action" in keys) invalid("editor-action invokes the element's current IME action")
    else Result.Success(ControlStep.EditorAction)

private fun parsePressStep(argsJson: String): Result<ControlStep, DeviceError> {
    val args = captureResult({ DeviceError("invalid_arguments", "action must be a string.") }) {
        appJson.decodeFromString<WirePressRequestArgs>(argsJson)
    }.getOrElse { return Result.Failure(it) }
    val action = args.action.orNull() ?: return invalid("press requires action")
    return Result.Success(ControlStep.Press(action))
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

private fun wireResultMappers(): Map<KClass<out DeviceResult>, (DeviceResult) -> WireDeviceResult> = mapOf(
    DeviceResult.Apps::class to { toWireAppsResult(it as DeviceResult.Apps) },
    DeviceResult.SearchConfig::class to { val r = it as DeviceResult.SearchConfig; WireSearchConfigResult(r.engine, r.apiKey) },
    DeviceResult.Posted::class to { WirePostedResult() },
    DeviceResult.Projects::class to { WireProjectsResult((it as DeviceResult.Projects).projects.map(::toWireProject)) },
    DeviceResult.ProjectCreated::class to { WireProjectCreatedResult(toWireProject((it as DeviceResult.ProjectCreated).project)) },
    DeviceResult.ProjectDeleted::class to { WireProjectDeletedResult(id = (it as DeviceResult.ProjectDeleted).id) },
    DeviceResult.ScheduleAccessResult::class to { toWireScheduleAccess((it as DeviceResult.ScheduleAccessResult).access) },
    DeviceResult.ScheduleListResult::class to { toWireScheduleListResult(it as DeviceResult.ScheduleListResult) },
    DeviceResult.ScheduleAdded::class to { WireScheduleAddedResult(toWireTask((it as DeviceResult.ScheduleAdded).task)) },
    DeviceResult.ScheduleRemoved::class to { toWireScheduleRemovedResult(it as DeviceResult.ScheduleRemoved) },
    DeviceResult.Status::class to { val r = it as DeviceResult.Status; WireStatusResult(r.connected, r.active, r.owned, r.stopped) },
    DeviceResult.Released::class to { WireReleasedResult() },
    DeviceResult.Launched::class to { val r = (it as DeviceResult.Launched).result; WireLaunchedResult(r.hidden, r.displayId, r.taskId) },
    DeviceResult.Captured::class to { toWireCapturedResult(it as DeviceResult.Captured) },
    DeviceResult.WaitIdle::class to { WireWaitIdleResult() },
    DeviceResult.Completed::class to { WireCompletedResult() },
    DeviceResult.BatchResults::class to { toWireBatchResults(it as DeviceResult.BatchResults) },
)

private fun toWireResult(result: DeviceResult): WireDeviceResult =
    wireResultMappers()[result::class]?.invoke(result) ?: WireCompletedResult()

private fun toWireAppsResult(result: DeviceResult.Apps) = WireAppsResult(result.apps.map(::toWireApp))

private fun toWireApp(app: InstalledApp) = WireAppResponse(
    app.name,
    app.packageName,
    app.launchers.map { WireAppLauncherResponse(it.name, it.component) },
)

private fun toWireScheduleListResult(result: DeviceResult.ScheduleListResult) =
    WireScheduleListResult(result.tasks.map(::toWireTask), result.exactAlarmsAllowed)

private fun toWireScheduleRemovedResult(result: DeviceResult.ScheduleRemoved): WireDeviceResult =
    if (result.deleted) WireScheduleDeletedResult(id = result.id)
    else WireScheduleCancelledResult(id = result.id)

private fun toWireCapturedResult(result: DeviceResult.Captured): WireCapturedResult {
    val r = result.result
    return WireCapturedResult(r.screenshotId, r.displayId, r.rotation, r.path, r.width, r.height, r.screenWidth, r.screenHeight, r.scaleX, r.scaleY)
}

private fun toWireBatchResults(result: DeviceResult.BatchResults) =
    WireBatchResults(result.entries.map { WireBatchStepEntry(it.command, toWireResult(it.result)) })

private fun toWireProject(item: DeviceProjectItem) = WireProjectEntry(item.id, item.name, item.folder, item.cwd)

private fun toWireScheduleAccess(access: ScheduleAccess) = WireScheduleAccess(
    exactAlarmsAllowed = access.exactAlarmsAllowed,
    notificationsAllowed = access.notificationsAllowed,
    settingsIntent = WireSettingsIntent(access.settingsAction, access.settingsData),
)

private fun toWireSchedule(schedule: TaskSchedule): WireTaskScheduleEntry = when (schedule) {
    is TaskSchedule.At -> WireAtScheduleEntry(at = schedule.at)
    is TaskSchedule.Cron -> WireCronScheduleEntry(cron = schedule.cron, timezone = schedule.timezone)
}

private fun toWireTaskAction(action: TaskAction): WireTaskActionEntry = when (action) {
    is TaskAction.Pi -> WirePiActionEntry(prompt = action.prompt)
    is TaskAction.Shell -> WireShellActionEntry(command = action.command)
    is TaskAction.AndroidIntent -> WireIntentActionEntry(intent = toWireIntentSpec(action.intent, mode = "activity"))
}

private fun toWireTask(task: DeviceTaskItem) = WireTaskEntry(
    id = task.id,
    name = task.name,
    schedule = toWireSchedule(task.schedule),
    action = toWireTaskAction(task.action),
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

private fun isQuotedJsonField(objJson: String, key: String): Boolean {
    val value = extractTopLevelJsonField(objJson, key) ?: return false
    return value.startsWith('"')
}

private fun rejectQuotedField(objJson: String, vararg keys: String): Result<Unit, DeviceError> {
    for (key in keys) {
        if (isQuotedJsonField(objJson, key)) return invalid("Invalid $key")
    }
    return Result.Success(Unit)
}

private fun invalid(message: String) = Result.Failure(DeviceError("invalid_arguments", message))

private fun validateCoord(value: Float?, name: String): Result<Float, DeviceError> =
    if (value != null && value.isFinite() && value >= 0f) Result.Success(value) else invalid("Invalid coordinate $name")
