package com.zoffl.android.bot.gateway.device

import com.zoffl.android.bot.gateway.schedule.ScheduleAccess
import com.zoffl.android.bot.gateway.schedule.TaskAction
import com.zoffl.android.bot.gateway.schedule.TaskRun
import com.zoffl.android.bot.gateway.schedule.TaskSchedule
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.appJson
import kotlin.reflect.KClass
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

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
