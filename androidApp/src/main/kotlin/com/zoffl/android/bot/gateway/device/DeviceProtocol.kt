package com.zoffl.android.bot.gateway.device

import com.zoffl.android.bot.gateway.schedule.ScheduleAccess
import com.zoffl.android.bot.gateway.schedule.TaskAction
import com.zoffl.android.bot.gateway.schedule.TaskRun
import com.zoffl.android.bot.gateway.schedule.TaskSchedule
import com.zoffl.android.bot.util.Result
import kotlin.reflect.KClass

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
