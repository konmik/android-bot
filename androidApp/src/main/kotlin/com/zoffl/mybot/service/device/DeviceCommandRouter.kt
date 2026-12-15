package com.zoffl.mybot.service.device

import android.util.Log
import com.zoffl.mybot.BuildConfig
import com.zoffl.mybot.gateway.device.ActionDisplay
import com.zoffl.mybot.gateway.device.BatchStepResult
import com.zoffl.mybot.gateway.device.ControlStep
import com.zoffl.mybot.gateway.device.DeviceActions
import com.zoffl.mybot.gateway.device.DeviceError
import com.zoffl.mybot.gateway.device.DeviceProjectItem
import com.zoffl.mybot.gateway.device.DeviceResult
import com.zoffl.mybot.gateway.device.DeviceTaskItem
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.gateway.device.HiddenApps
import com.zoffl.mybot.gateway.device.IncomingDeviceOperation
import com.zoffl.mybot.gateway.device.IncomingDeviceRequest
import com.zoffl.mybot.gateway.device.controlStepCommand
import com.zoffl.mybot.gateway.notifications.NotificationFailure
import com.zoffl.mybot.gateway.notifications.UserNotifications
import com.zoffl.mybot.gateway.schedule.AndroidScheduleAlarms
import com.zoffl.mybot.gateway.schedule.ScheduledTask
import com.zoffl.mybot.gateway.schedule.TaskAction
import com.zoffl.mybot.gateway.schedule.TaskSchedule
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.stateful.projects.Project
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.projects.ProjectSessionRegistry
import com.zoffl.mybot.stateful.projects.projectCwd
import com.zoffl.mybot.stateful.schedule.CronExpression
import com.zoffl.mybot.stateful.schedule.ScheduleTasks
import com.zoffl.mybot.stateful.schedule.TaskReference
import com.zoffl.mybot.stateful.schedule.canonicalScheduleDirectory
import com.zoffl.mybot.stateful.search.DefaultSearchEngineFailure
import com.zoffl.mybot.stateful.search.StoredWebSearch
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.map
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

class DeviceCommandRouter(
    private val search: StoredWebSearch,
    private val notifications: UserNotifications,
    private val projects: ProjectChats,
    private val schedules: ScheduleTasks,
    private val alarms: AndroidScheduleAlarms,
    private val conversations: ProjectSessionRegistry,
    private val deviceControl: AndroidDeviceControl,
    private val hiddenApps: HiddenApps,
) {
    suspend fun execute(request: IncomingDeviceRequest): Result<DeviceResult, DeviceError> {
        currentCoroutineContext().ensureActive()
        return when (val op = request.operation) {
            is IncomingDeviceOperation.Apps -> deviceControl.ownerContext(request.owner).flatMap { ctx ->
                hiddenApps.lookup(request.owner, ctx.policy, op.query.orEmpty()).map { apps ->
                    DeviceResult.Apps(if (op.limit != null) apps.take(op.limit) else apps)
                }
            }
            IncomingDeviceOperation.SearchConfig -> deviceControl.ownerContext(request.owner).flatMap { readSearchSettings() }
            is IncomingDeviceOperation.Notification -> deviceControl.ownerContext(request.owner).flatMap { postNotification(request.id, op, it.cwd) }
            IncomingDeviceOperation.ListProjects -> deviceControl.ownerContext(request.owner).map {
                DeviceResult.Projects(projects.state.value.projects.projects.map(::toProjectItem))
            }
            is IncomingDeviceOperation.CreateProject -> deviceControl.ownerContext(request.owner).flatMap {
                projects.create(op.name, op.folder).let { res ->
                    when (res) {
                        is Result.Failure -> Result.Failure(DeviceError("invalid_arguments", res.error))
                        is Result.Success -> Result.Success(DeviceResult.ProjectCreated(toProjectItem(res.value)))
                    }
                }
            }
            is IncomingDeviceOperation.DeleteProject -> deviceControl.ownerContext(request.owner).flatMap {
                deleteProject(op.folder).let { res ->
                    when (res) {
                        is Result.Failure -> Result.Failure(DeviceError("invalid_arguments", res.error))
                        is Result.Success -> Result.Success(DeviceResult.ProjectDeleted(op.folder))
                    }
                }
            }
            IncomingDeviceOperation.ScheduleStatus -> deviceControl.ownerContext(request.owner).flatMap {
                alarms.access().let { res ->
                    when (res) {
                        is Result.Failure -> Result.Failure(DeviceError("schedule_failed", res.error))
                        is Result.Success -> Result.Success(DeviceResult.ScheduleAccessResult(res.value))
                    }
                }
            }
            IncomingDeviceOperation.ScheduleList -> deviceControl.ownerContext(request.owner).flatMap {
                val tasks = schedules.tasks().getOrElse { return@flatMap Result.Failure(DeviceError("schedule_failed", it)) }
                val allowed = alarms.canSchedule().getOrElse { return@flatMap Result.Failure(DeviceError("schedule_failed", it)) }
                Result.Success(DeviceResult.ScheduleListResult(tasks.map(::toTaskItem), allowed))
            }
            is IncomingDeviceOperation.ScheduleAdd -> deviceControl.ownerContext(request.owner).flatMap { addSchedule(request.id, op) }
            is IncomingDeviceOperation.ScheduleCancel -> deviceControl.ownerContext(request.owner).flatMap { removeSchedule(op.reference, delete = false) }
            is IncomingDeviceOperation.ScheduleDelete -> deviceControl.ownerContext(request.owner).flatMap { removeSchedule(op.reference, delete = true) }
            IncomingDeviceOperation.Status -> deviceControl.ownerStatus(request.owner).map {
                DeviceResult.Status(it.connected, it.active, it.owned, it.stopped)
            }
            IncomingDeviceOperation.Release -> deviceControl.ownerContext(request.owner).flatMap {
                deviceControl.finish(request.owner)
                Result.Success(DeviceResult.Released)
            }
            is IncomingDeviceOperation.Control -> runControl(request.owner, op.step, op.hidden, request.timeoutMs)
            is IncomingDeviceOperation.Batch -> runBatch(request.owner, op, request.timeoutMs)
        }
    }

    private suspend fun removeSchedule(reference: String, delete: Boolean): Result<DeviceResult, DeviceError> {
        val id = TaskReference.decode(reference) ?: return invalid("id must be a canonical task reference.")
        val outcome = if (delete) schedules.delete(id) else schedules.cancel(id)
        outcome.getOrElse { return invalid(it) }
        return Result.Success(DeviceResult.ScheduleRemoved(reference, delete))
    }

    private suspend fun addSchedule(requestId: String, op: IncomingDeviceOperation.ScheduleAdd): Result<DeviceResult, DeviceError> {
        val rawCwd = op.cwd
        if (rawCwd.length > 4096 || !rawCwd.startsWith('/') || '\\' in rawCwd || rawCwd.split('/').any { it == ".." || it == "." }) {
            return invalid("cwd must be an absolute Linux path without dot segments.")
        }
        val cwd = canonicalScheduleDirectory(rawCwd)
        if (!conversations.acceptsDirectory(cwd)) return invalid("The project is unavailable.")
        if (listOf("/workspace", "/projects", "/root", "/tmp").none { cwd == it || cwd.startsWith("$it/") }) {
            return invalid("cwd must be inside /workspace, /projects, /root or /tmp.")
        }
        if ((op.at == null) == (op.cron == null)) return invalid("Choose exactly one of at or cron.")
        val now = alarms.currentTime()
        val schedule: TaskSchedule
        val next: Instant
        if (op.at != null) {
            val time = captureResult({ DeviceError("invalid_arguments", it.message ?: "Invalid timestamp.") }) {
                OffsetDateTime.parse(op.at).toInstant()
            }.getOrElse { return Result.Failure(it) }
            if (time <= now) return invalid("at must be a future timestamp with an offset.")
            schedule = TaskSchedule.At(time.toString())
            next = time
        } else {
            val zone = captureResult({ DeviceError("invalid_arguments", it.message ?: "Invalid timezone.") }) {
                ZoneId.of(op.timezone ?: ZoneId.systemDefault().id)
            }.getOrElse { return Result.Failure(it) }
            val expr = op.cron!!
            if (expr.length > 256) return invalid("Cron is too long.")
            next = CronExpression.create(expr).getOrElse { return invalid(it) }.next(now, zone).getOrElse { return invalid(it) }
            schedule = TaskSchedule.Cron(expr, zone.id)
        }
        when (val action = op.action) {
            is TaskAction.Pi -> if (action.prompt.isBlank() || action.prompt.length > 32768) return invalid("Invalid ${BuildConfig.APP_NAME} prompt.")
            is TaskAction.Shell -> if (action.command.isBlank() || action.command.length > 32768) return invalid("Invalid shell command.")
            is TaskAction.AndroidIntent -> DeviceActions.validateIntent(action.intent).getOrElse { return Result.Failure(it) }
        }
        if (op.timeoutSeconds !in 1..3600) return invalid("timeoutSeconds must be between 1 and 3600.")
        if (op.name != null && op.name.length > 256) return invalid("Task name is too long.")
        val task = schedules.add(requestId, op.name, schedule, op.action, cwd, op.timeoutSeconds, next).getOrElse { error ->
            return if (error == ScheduleTasks.EXACT_ALARM_REQUIRED) {
                val access = alarms.access().getOrElse { null }
                Result.Failure(DeviceError("permission_required", "Enable Alarms & reminders for ${BuildConfig.APP_NAME} before scheduling tasks.", access))
            } else invalid(error)
        }
        return Result.Success(DeviceResult.ScheduleAdded(toTaskItem(task)))
    }

    private suspend fun runControl(owner: String, step: ControlStep, hidden: Boolean?, timeoutMs: Long): Result<DeviceResult, DeviceError> {
        val policy = deviceControl.displayPolicy(owner).getOrElse { return Result.Failure(it) }
        validateControlPolicy(policy, step, hidden).handleFailure { return Result.Failure(it) }
        val display = if (hidden == false) ActionDisplay.Physical else ActionDisplay.Hidden
        return deviceControl.executeStep(owner, step, display, timeoutMs)
    }

    private suspend fun runBatch(owner: String, op: IncomingDeviceOperation.Batch, timeoutMs: Long): Result<DeviceResult, DeviceError> {
        val policy = deviceControl.displayPolicy(owner).getOrElse { return Result.Failure(it) }
        for (item in op.steps) validateControlPolicy(policy, item.step, item.hidden).handleFailure { return Result.Failure(it) }
        return deviceControl.executeBatch(owner, op.steps, timeoutMs).map(DeviceResult::BatchResults)
    }

    private fun validateControlPolicy(policy: DisplayPolicy, step: ControlStep, hidden: Boolean?): Result<Unit, DeviceError> {
        if (policy == DisplayPolicy.VirtualOnly && hidden == false) {
            return Result.Failure(DeviceError("policy_denied", "This conversation can only control an app on a virtual display."))
        }
        if (step is ControlStep.Press) return DeviceActions.validatePress(policy, step.action)
        return Result.Success(Unit)
    }

    private suspend fun readSearchSettings(): Result<DeviceResult, DeviceError> {
        val selection = search.readDefaultEngine().getOrElse {
            return Result.Failure(when (it) {
                DefaultSearchEngineFailure.SettingsUnreadable -> DeviceError("search_failed", "Could not read search settings.")
                DefaultSearchEngineFailure.DefaultUnavailable -> DeviceError("search_not_configured", "Select a default search engine in Web search settings.")
            })
        }
        return Result.Success(DeviceResult.SearchConfig(selection.id, selection.apiKey))
    }

    private suspend fun postNotification(requestId: String, op: IncomingDeviceOperation.Notification, cwd: String?): Result<DeviceResult, DeviceError> {
        val folder = op.bot ?: cwd?.removePrefix("/projects/")?.takeIf { it != cwd }?.substringBefore('/')
        val projectFolder = folder?.let { target ->
            val exists = projects.hasProject(target).getOrElse { return Result.Failure(DeviceError("notification_failed", it)) }
            if (op.bot != null && !exists) return Result.Failure(DeviceError("unknown_bot", "No bot has folder ${op.bot}."))
            target.takeIf { exists }
        }
        notifications.post(requestId, op.title, op.body, projectFolder).handleFailure {
            return Result.Failure(when (it) {
                NotificationFailure.PermissionRequired -> DeviceError("permission_required", "Allow ${BuildConfig.APP_NAME} notifications in Android Settings.")
                is NotificationFailure.Failed -> DeviceError("notification_failed", it.message)
            })
        }
        return Result.Success(DeviceResult.Posted)
    }

    private suspend fun deleteProject(folder: String): Result<Unit, String> {
        val project = projects.beginDelete(folder).getOrElse { return Result.Failure(it) }
        var removed = false
        return try {
            schedules.deleteForDirectory(projectCwd(project)).getOrElse { return Result.Failure(it) }
            projects.completeDelete(project).getOrElse { return Result.Failure(it) }
            removed = true
            Result.Success(Unit)
        } finally {
            if (!removed) withContext(NonCancellable) {
                captureResult("Could not restore deleted project.") { projects.cancelDelete(project) }
                    .handleFailure { Log.w("DeviceCommandRouter", it) }
            }
        }
    }

    private fun toProjectItem(project: Project) = DeviceProjectItem(project.folder, project.name, project.folder, projectCwd(project))

    private fun toTaskItem(task: ScheduledTask) = DeviceTaskItem(
        TaskReference.encode(task.id), task.name, task.schedule, task.action, task.cwd,
        task.timeoutSeconds, task.status, task.nextRunAt, task.lastRun, task.priorRuns,
    )

    private fun invalid(message: String) = Result.Failure(DeviceError("invalid_arguments", message))
}
