package com.zoffl.android.bot.service.device

import com.zoffl.android.bot.BuildConfig
import com.zoffl.android.bot.gateway.device.ControlStep
import com.zoffl.android.bot.gateway.device.DeviceActions
import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.gateway.device.DeviceProjectItem
import com.zoffl.android.bot.gateway.device.DeviceResult
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.gateway.device.HiddenApps
import com.zoffl.android.bot.gateway.device.IncomingDeviceOperation
import com.zoffl.android.bot.gateway.device.IncomingDeviceRequest
import com.zoffl.android.bot.gateway.device.requestedIntentDisplay
import com.zoffl.android.bot.gateway.notifications.NotificationFailure
import com.zoffl.android.bot.gateway.notifications.UserNotifications
import com.zoffl.android.bot.gateway.schedule.AndroidScheduleAlarms
import com.zoffl.android.bot.gateway.schedule.ScheduledTask
import com.zoffl.android.bot.gateway.schedule.TaskSchedule
import com.zoffl.android.bot.service.analytics.AnalyticsTracker
import com.zoffl.android.bot.stateful.device.AndroidDeviceControl
import com.zoffl.android.bot.stateful.projects.Project
import com.zoffl.android.bot.stateful.projects.ProjectChats
import com.zoffl.android.bot.stateful.projects.ProjectSessionRegistry
import com.zoffl.android.bot.stateful.projects.projectCwd
import com.zoffl.android.bot.stateful.schedule.ScheduleTasks
import com.zoffl.android.bot.stateful.schedule.TaskReference
import com.zoffl.android.bot.stateful.schedule.canonicalScheduleDirectory
import com.zoffl.android.bot.stateful.search.DefaultSearchEngineFailure
import com.zoffl.android.bot.stateful.search.StoredWebSearch
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.flatMap
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.map
import java.time.Instant
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

fun invalidDeviceArguments(message: String): Result.Failure<DeviceError> =
    Result.Failure(DeviceError("invalid_arguments", message))

class DeviceCommandRouter(
    private val search: StoredWebSearch,
    private val notifications: UserNotifications,
    private val projects: ProjectChats,
    private val schedules: ScheduleTasks,
    private val alarms: AndroidScheduleAlarms,
    private val conversations: ProjectSessionRegistry,
    private val deviceControl: AndroidDeviceControl,
    private val hiddenApps: HiddenApps,
    private val analytics: AnalyticsTracker,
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
    ): Result<DeviceResult, DeviceError> =
        executeProjectOrUserOperation(requestId, owner, policy, cwd, op)
            ?: executeScheduleGroup(requestId, op)
            ?: executeControlSessionOperation(owner, op)

    private suspend fun executeProjectOrUserOperation(
        requestId: String,
        owner: String,
        policy: DisplayPolicy,
        cwd: String?,
        op: IncomingDeviceOperation.Authorized,
    ): Result<DeviceResult, DeviceError>? =
        executeProjectOperation(op) ?: executeUserOperation(requestId, owner, policy, cwd, op)

    private suspend fun executeProjectOperation(op: IncomingDeviceOperation.Authorized): Result<DeviceResult, DeviceError>? =
        if (op is IncomingDeviceOperation.ListProjects) listProjects() else executeProjectMutation(op)

    private suspend fun executeProjectMutation(op: IncomingDeviceOperation.Authorized): Result<DeviceResult, DeviceError>? =
        when (op) {
            is IncomingDeviceOperation.CreateProject -> createProject(op)
            is IncomingDeviceOperation.DeleteProject -> deleteProject(op)
            else -> null
        }

    private suspend fun executeUserOperation(
        requestId: String,
        owner: String,
        policy: DisplayPolicy,
        cwd: String?,
        op: IncomingDeviceOperation.Authorized,
    ): Result<DeviceResult, DeviceError>? =
        if (op is IncomingDeviceOperation.Apps) {
            lookupApps(owner, policy, op)
        } else {
            executeSearchOrNotification(requestId, cwd, op)
        }

    private suspend fun executeSearchOrNotification(
        requestId: String,
        cwd: String?,
        op: IncomingDeviceOperation.Authorized,
    ): Result<DeviceResult, DeviceError>? {
        if (op is IncomingDeviceOperation.SearchConfig) return readSearchSettings()
        return executeNotification(requestId, cwd, op)
    }

    private suspend fun executeNotification(
        requestId: String,
        cwd: String?,
        op: IncomingDeviceOperation.Authorized,
    ): Result<DeviceResult, DeviceError>? {
        if (op is IncomingDeviceOperation.Notification) return postNotification(requestId, op, cwd)
        return null
    }

    private suspend fun executeScheduleGroup(
        requestId: String,
        op: IncomingDeviceOperation.Authorized,
    ): Result<DeviceResult, DeviceError>? =
        executeScheduleReadOperation(op) ?: executeScheduleWriteOperation(requestId, op)

    private suspend fun executeScheduleReadOperation(
        op: IncomingDeviceOperation.Authorized,
    ): Result<DeviceResult, DeviceError>? {
        if (op is IncomingDeviceOperation.ScheduleStatus) return scheduleStatus()
        return executeScheduleListOperation(op)
    }

    private suspend fun executeScheduleListOperation(
        op: IncomingDeviceOperation.Authorized,
    ): Result<DeviceResult, DeviceError>? {
        if (op is IncomingDeviceOperation.ScheduleList) return listSchedules()
        return null
    }

    private suspend fun executeScheduleWriteOperation(
        requestId: String,
        op: IncomingDeviceOperation.Authorized,
    ): Result<DeviceResult, DeviceError>? =
        if (op is IncomingDeviceOperation.ScheduleAdd) {
            addSchedule(requestId, op)
        } else {
            executeScheduleRemovalOperation(op)
        }

    private suspend fun executeScheduleRemovalOperation(
        op: IncomingDeviceOperation.Authorized,
    ): Result<DeviceResult, DeviceError>? = when (op) {
        is IncomingDeviceOperation.ScheduleCancel -> removeSchedule(op.reference, delete = false)
        is IncomingDeviceOperation.ScheduleDelete -> removeSchedule(op.reference, delete = true)
        else -> null
    }

    private suspend fun executeControlSessionOperation(
        owner: String,
        op: IncomingDeviceOperation.Authorized,
    ): Result<DeviceResult, DeviceError> = when (op) {
        is IncomingDeviceOperation.InvalidAuthorized -> Result.Failure(op.error)
        else -> releaseOwner(owner)
    }

    private suspend fun lookupApps(
        owner: String,
        policy: DisplayPolicy,
        op: IncomingDeviceOperation.Apps,
    ): Result<DeviceResult, DeviceError> = hiddenApps.lookup(owner, policy, op.query.orEmpty()).map { apps ->
        DeviceResult.Apps(if (op.limit != null) apps.take(op.limit) else apps)
    }

    private suspend fun listProjects(): Result<DeviceResult, DeviceError> = when (val result = projects.listProjects()) {
        is Result.Failure -> invalidDeviceArguments(result.error)
        is Result.Success -> Result.Success(DeviceResult.Projects(result.value.map(::toProjectItem)))
    }

    private suspend fun createProject(op: IncomingDeviceOperation.CreateProject): Result<DeviceResult, DeviceError> =
        when (val result = projects.create(op.name, op.folder)) {
            is Result.Failure -> invalidDeviceArguments(result.error)
            is Result.Success -> {
                analytics.trackBotCreated()
                Result.Success(DeviceResult.ProjectCreated(toProjectItem(result.value)))
            }
        }

    private suspend fun deleteProject(op: IncomingDeviceOperation.DeleteProject): Result<DeviceResult, DeviceError> =
        when (val result = projects.delete(op.folder)) {
            is Result.Failure -> invalidDeviceArguments(result.error)
            is Result.Success -> {
                analytics.trackBotDeleted()
                Result.Success(DeviceResult.ProjectDeleted(op.folder))
            }
        }

    private suspend fun scheduleStatus(): Result<DeviceResult, DeviceError> = when (val result = alarms.access()) {
        is Result.Failure -> Result.Failure(DeviceError("schedule_failed", result.error))
        is Result.Success -> Result.Success(DeviceResult.ScheduleAccessResult(result.value))
    }

    private suspend fun releaseOwner(owner: String): Result<DeviceResult, DeviceError> {
        deviceControl.finish(owner)
        return Result.Success(DeviceResult.Released)
    }

    private suspend fun listSchedules(): Result<DeviceResult, DeviceError> {
        val tasks = schedules.tasks().getOrElse { return Result.Failure(DeviceError("schedule_failed", it)) }
        val allowed = alarms.canSchedule().getOrElse { return Result.Failure(DeviceError("schedule_failed", it)) }
        return Result.Success(DeviceResult.ScheduleListResult(tasks.map(::toDeviceTaskItem), allowed))
    }

    private suspend fun removeSchedule(reference: String, delete: Boolean): Result<DeviceResult, DeviceError> {
        val id = TaskReference.decode(reference) ?: return invalidDeviceArguments("id must be a canonical task reference.")
        val outcome = if (delete) schedules.delete(id) else schedules.cancel(id)
        val removed = outcome.getOrElse { return invalidDeviceArguments(it) }
        if (removed) trackScheduleRemoved(delete)
        return Result.Success(DeviceResult.ScheduleRemoved(reference, delete))
    }

    private fun trackScheduleRemoved(delete: Boolean) {
        if (delete) analytics.trackScheduledTaskDeleted() else analytics.trackScheduledTaskCancelled()
    }

    private suspend fun addSchedule(requestId: String, op: IncomingDeviceOperation.ScheduleAdd): Result<DeviceResult, DeviceError> =
        when (val existing = findExistingSchedule(requestId)) {
            is Result.Failure -> existing
            is Result.Success -> addOrReturnExisting(requestId, existing.value, op)
        }

    private suspend fun findExistingSchedule(requestId: String): Result<ScheduledTask?, DeviceError> {
        val tasks = schedules.tasks().getOrElse { return invalidDeviceArguments(it) }
        return Result.Success(findTaskByRequestId(tasks, requestId))
    }

    private suspend fun addOrReturnExisting(
        requestId: String,
        existing: ScheduledTask?,
        op: IncomingDeviceOperation.ScheduleAdd,
    ): Result<DeviceResult, DeviceError> {
        if (existing != null) return Result.Success(DeviceResult.ScheduleAdded(toDeviceTaskItem(existing)))
        return when (val parsed = op.parsed) {
            is Result.Failure -> parsed
            is Result.Success -> createValidatedSchedule(requestId, parsed.value)
        }
    }

    private suspend fun createValidatedSchedule(
        requestId: String,
        args: IncomingDeviceOperation.ScheduleAddArgs,
    ): Result<DeviceResult, DeviceError> {
        val cwd = validateScheduleDirectory(args.cwd).getOrElse { return Result.Failure(it) }
        return scheduleValidatedTask(requestId, args, cwd)
    }

    private suspend fun scheduleValidatedTask(
        requestId: String,
        args: IncomingDeviceOperation.ScheduleAddArgs,
        cwd: String,
    ): Result<DeviceResult, DeviceError> {
        val resolved = resolveTaskSchedule(args, alarms.currentTime()).getOrElse { return Result.Failure(it) }
        validateScheduleActionAndLimits(args).handleFailure { return Result.Failure(it) }
        return persistSchedule(requestId, args, cwd, resolved.first, resolved.second)
    }

    private fun validateScheduleDirectory(rawCwd: String): Result<String, DeviceError> {
        if (!isValidRawScheduleDirectory(rawCwd)) {
            return invalidDeviceArguments("cwd must be an absolute Linux path without dot segments.")
        }
        val cwd = canonicalScheduleDirectory(rawCwd)
        if (!conversations.acceptsDirectory(cwd)) return invalidDeviceArguments("The project is unavailable.")
        if (!isAllowedScheduleRoot(cwd)) {
            return invalidDeviceArguments("cwd must be inside /workspace, /projects, /root or /tmp.")
        }
        return Result.Success(cwd)
    }

    private suspend fun persistSchedule(
        requestId: String,
        args: IncomingDeviceOperation.ScheduleAddArgs,
        cwd: String,
        schedule: TaskSchedule,
        next: Instant,
    ): Result<DeviceResult, DeviceError> =
        when (val result = schedules.add(requestId, args.name, schedule, args.action, cwd, args.timeoutSeconds, next)) {
            is Result.Success -> {
                if (result.value.created) analytics.trackScheduledTaskCreated(schedule, args.action)
                Result.Success(DeviceResult.ScheduleAdded(toDeviceTaskItem(result.value.task)))
            }
            is Result.Failure -> scheduleAddFailure(result.error)
        }

    private suspend fun scheduleAddFailure(error: String): Result<DeviceResult, DeviceError> {
        if (error != ScheduleTasks.EXACT_ALARM_REQUIRED) return invalidDeviceArguments(error)
        val access = alarms.access().getOrElse { null }
        return Result.Failure(
            DeviceError(
                "permission_required",
                "Enable Alarms & reminders for ${BuildConfig.APP_NAME} before scheduling tasks.",
                access,
            ),
        )
    }

    private suspend fun runControl(owner: String, step: ControlStep, hidden: Boolean?, timeoutMs: Long): Result<DeviceResult, DeviceError> {
        val policy = deviceControl.displayPolicy(owner).getOrElse { return Result.Failure(it) }
        validateControlPolicy(policy, step, hidden).handleFailure { return Result.Failure(it) }
        val display = requestedIntentDisplay(hidden)
        return deviceControl.executeStep(owner, step, display, timeoutMs)
    }

    private suspend fun runBatch(owner: String, op: IncomingDeviceOperation.Batch, timeoutMs: Long): Result<DeviceResult, DeviceError> {
        val policy = deviceControl.displayPolicy(owner).getOrElse { return Result.Failure(it) }
        for (item in op.steps) validateControlPolicy(policy, item.step, item.hidden).handleFailure { return Result.Failure(it) }
        return deviceControl.executeBatch(owner, op.steps, timeoutMs).map(DeviceResult::BatchResults)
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

    private suspend fun postNotification(
        requestId: String,
        op: IncomingDeviceOperation.Notification,
        cwd: String?,
    ): Result<DeviceResult, DeviceError> {
        val projectFolder = resolveNotificationFolder(op.bot, cwd).getOrElse { return Result.Failure(it) }
        notifications.post(requestId, op.title, op.body, projectFolder).handleFailure {
            return Result.Failure(notificationError(it))
        }
        return Result.Success(DeviceResult.Posted)
    }

    private suspend fun resolveNotificationFolder(bot: String?, cwd: String?): Result<String?, DeviceError> {
        val target = bot ?: projectFolderFromCwd(cwd) ?: return Result.Success(null)
        return verifyNotificationFolder(target, explicitBot = bot != null)
    }

    private suspend fun verifyNotificationFolder(target: String, explicitBot: Boolean): Result<String?, DeviceError> {
        val exists = projects.hasProject(target).getOrElse { return Result.Failure(DeviceError("notification_failed", it)) }
        return selectNotificationFolder(target, exists, explicitBot)
    }

    private fun validateControlPolicy(policy: DisplayPolicy, step: ControlStep, hidden: Boolean?): Result<Unit, DeviceError> {
        if (policy == DisplayPolicy.VirtualOnly && hidden == false) {
            return Result.Failure(DeviceError("policy_denied", "This conversation can only control an app on a virtual display."))
        }
        if (step is ControlStep.Press) return DeviceActions.validatePress(policy, step.action)
        return Result.Success(Unit)
    }

    private fun projectFolderFromCwd(cwd: String?): String? {
        if (cwd == null || !cwd.startsWith("/projects/")) return null
        return cwd.removePrefix("/projects/").substringBefore('/')
    }

    private fun selectNotificationFolder(target: String, exists: Boolean, explicitBot: Boolean): Result<String?, DeviceError> {
        if (exists) return Result.Success(target)
        return if (explicitBot) Result.Failure(DeviceError("unknown_bot", "No bot has folder $target.")) else Result.Success(null)
    }

    private fun notificationError(failure: NotificationFailure): DeviceError = when (failure) {
        NotificationFailure.PermissionRequired -> DeviceError("permission_required", "Allow ${BuildConfig.APP_NAME} notifications in Android Settings.")
        is NotificationFailure.Failed -> DeviceError("notification_failed", failure.message)
    }

    private fun toProjectItem(project: Project): DeviceProjectItem =
        DeviceProjectItem(project.folder, project.name, project.folder, projectCwd(project))
}
