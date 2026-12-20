package com.zoffl.mybot.service.device

import com.zoffl.mybot.BuildConfig
import com.zoffl.mybot.gateway.device.ActionDisplay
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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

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
            IncomingDeviceOperation.Status -> deviceControl.ownerStatus(request.owner).map {
                DeviceResult.Status(it.connected, it.active, it.owned, it.stopped)
            }
            is IncomingDeviceOperation.Control -> runControl(request.owner, op.step, op.hidden, request.timeoutMs)
            is IncomingDeviceOperation.Batch -> runBatch(request.owner, op, request.timeoutMs)
            is IncomingDeviceOperation.Authorized -> deviceControl.ownerContext(request.owner).flatMap { ctx ->
                executeAuthorized(request.id, request.owner, ctx.policy, ctx.cwd, op)
            }
        }
    }

    private suspend fun executeAuthorized(
        requestId: String,
        owner: String,
        policy: DisplayPolicy,
        cwd: String?,
        op: IncomingDeviceOperation.Authorized,
    ): Result<DeviceResult, DeviceError> = when (op) {
        is IncomingDeviceOperation.Apps -> hiddenApps.lookup(owner, policy, op.query.orEmpty()).map { apps ->
            DeviceResult.Apps(if (op.limit != null) apps.take(op.limit) else apps)
        }
        IncomingDeviceOperation.SearchConfig -> readSearchSettings()
        is IncomingDeviceOperation.Notification -> postNotification(requestId, op, cwd)
        IncomingDeviceOperation.ListProjects -> when (val result = projects.listProjects()) {
            is Result.Failure -> invalid(result.error)
            is Result.Success -> Result.Success(DeviceResult.Projects(result.value.map(::toProjectItem)))
        }
        is IncomingDeviceOperation.CreateProject -> when (val result = projects.create(op.name, op.folder)) {
            is Result.Failure -> invalid(result.error)
            is Result.Success -> Result.Success(DeviceResult.ProjectCreated(toProjectItem(result.value)))
        }
        is IncomingDeviceOperation.DeleteProject -> when (val result = projects.delete(op.folder)) {
            is Result.Failure -> invalid(result.error)
            is Result.Success -> Result.Success(DeviceResult.ProjectDeleted(op.folder))
        }
        IncomingDeviceOperation.ScheduleStatus -> when (val result = alarms.access()) {
            is Result.Failure -> Result.Failure(DeviceError("schedule_failed", result.error))
            is Result.Success -> Result.Success(DeviceResult.ScheduleAccessResult(result.value))
        }
        IncomingDeviceOperation.ScheduleList -> listSchedules()
        is IncomingDeviceOperation.ScheduleAdd -> addSchedule(requestId, op)
        is IncomingDeviceOperation.ScheduleCancel -> removeSchedule(op.reference, delete = false)
        is IncomingDeviceOperation.ScheduleDelete -> removeSchedule(op.reference, delete = true)
        IncomingDeviceOperation.Release -> {
            deviceControl.finish(owner)
            Result.Success(DeviceResult.Released)
        }
        is IncomingDeviceOperation.InvalidAuthorized -> Result.Failure(op.error)
    }

    private suspend fun listSchedules(): Result<DeviceResult, DeviceError> {
        val tasks = schedules.tasks().getOrElse { return Result.Failure(DeviceError("schedule_failed", it)) }
        val allowed = alarms.canSchedule().getOrElse { return Result.Failure(DeviceError("schedule_failed", it)) }
        return Result.Success(DeviceResult.ScheduleListResult(tasks.map(::toTaskItem), allowed))
    }

    private suspend fun removeSchedule(reference: String, delete: Boolean): Result<DeviceResult, DeviceError> {
        val id = TaskReference.decode(reference) ?: return invalid("id must be a canonical task reference.")
        val outcome = if (delete) schedules.delete(id) else schedules.cancel(id)
        outcome.getOrElse { return invalid(it) }
        return Result.Success(DeviceResult.ScheduleRemoved(reference, delete))
    }

    private suspend fun addSchedule(requestId: String, op: IncomingDeviceOperation.ScheduleAdd): Result<DeviceResult, DeviceError> {
        val existing = schedules.tasks().getOrElse { return invalid(it) }
            .firstOrNull { it.requestId == requestId }
        if (existing != null) return Result.Success(DeviceResult.ScheduleAdded(toTaskItem(existing)))
        val args = op.parsed.getOrElse { return Result.Failure(it) }
        val rawCwd = args.cwd
        if (rawCwd.length > 4096 || !rawCwd.startsWith('/') || '\\' in rawCwd || rawCwd.split('/').any { it == ".." || it == "." }) {
            return invalid("cwd must be an absolute Linux path without dot segments.")
        }
        val cwd = canonicalScheduleDirectory(rawCwd)
        if (!conversations.acceptsDirectory(cwd)) return invalid("The project is unavailable.")
        if (listOf("/workspace", "/projects", "/root", "/tmp").none { cwd == it || cwd.startsWith("$it/") }) {
            return invalid("cwd must be inside /workspace, /projects, /root or /tmp.")
        }
        if ((args.at == null) == (args.cron == null)) return invalid("Choose exactly one of at or cron.")
        val now = alarms.currentTime()
        val schedule: TaskSchedule
        val next: Instant
        if (args.at != null) {
            val time = captureResult({ DeviceError("invalid_arguments", it.message ?: "Invalid timestamp.") }) {
                OffsetDateTime.parse(args.at).toInstant()
            }.getOrElse { return Result.Failure(it) }
            if (time <= now) return invalid("at must be a future timestamp with an offset.")
            schedule = TaskSchedule.At(time.toString())
            next = time
        } else {
            val zone = captureResult({ DeviceError("invalid_arguments", it.message ?: "Invalid timezone.") }) {
                ZoneId.of(args.timezone ?: ZoneId.systemDefault().id)
            }.getOrElse { return Result.Failure(it) }
            val expr = args.cron!!
            if (expr.length > 256) return invalid("Cron is too long.")
            next = CronExpression.create(expr).getOrElse { return invalid(it) }.next(now, zone).getOrElse { return invalid(it) }
            schedule = TaskSchedule.Cron(expr, zone.id)
        }
        when (val action = args.action) {
            is TaskAction.Pi -> if (action.prompt.isBlank() || action.prompt.length > 32768) return invalid("Invalid ${BuildConfig.APP_NAME} prompt.")
            is TaskAction.Shell -> if (action.command.isBlank() || action.command.length > 32768) return invalid("Invalid shell command.")
            is TaskAction.AndroidIntent -> DeviceActions.validateIntent(action.intent).getOrElse { return Result.Failure(it) }
        }
        if (args.timeoutSeconds !in 1..3600) return invalid("timeoutSeconds must be between 1 and 3600.")
        if (args.name != null && args.name.length > 256) return invalid("Task name is too long.")
        val task = schedules.add(requestId, args.name, schedule, args.action, cwd, args.timeoutSeconds, next).getOrElse { error ->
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

    private fun toProjectItem(project: Project) = DeviceProjectItem(project.folder, project.name, project.folder, projectCwd(project))

    private fun toTaskItem(task: ScheduledTask) = DeviceTaskItem(
        TaskReference.encode(task.id), task.name, task.schedule, task.action, task.cwd,
        task.timeoutSeconds, task.status, task.nextRunAt, task.lastRun, task.priorRuns,
    )

    private fun invalid(message: String) = Result.Failure(DeviceError("invalid_arguments", message))
}
