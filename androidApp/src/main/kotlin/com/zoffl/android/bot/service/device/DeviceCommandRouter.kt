package com.zoffl.android.bot.service.device

import com.zoffl.android.bot.BuildConfig
import com.zoffl.android.bot.analytics.AppAnalytics
import com.zoffl.android.bot.analytics.CoreAppEvent
import com.zoffl.android.bot.analytics.ScheduleAppEvent
import com.zoffl.android.bot.gateway.device.ControlStep
import com.zoffl.android.bot.gateway.device.DeviceActions
import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.gateway.device.DeviceProjectItem
import com.zoffl.android.bot.gateway.device.DeviceResult
import com.zoffl.android.bot.gateway.device.DeviceTaskItem
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.gateway.device.HiddenApps
import com.zoffl.android.bot.gateway.device.IncomingDeviceOperation
import com.zoffl.android.bot.gateway.device.IncomingDeviceRequest
import com.zoffl.android.bot.gateway.device.requestedIntentDisplay
import com.zoffl.android.bot.gateway.notifications.NotificationFailure
import com.zoffl.android.bot.gateway.notifications.UserNotifications
import com.zoffl.android.bot.gateway.schedule.AndroidScheduleAlarms
import com.zoffl.android.bot.gateway.schedule.ScheduledTask
import com.zoffl.android.bot.gateway.schedule.TaskAction
import com.zoffl.android.bot.gateway.schedule.TaskSchedule
import com.zoffl.android.bot.stateful.device.AndroidDeviceControl
import com.zoffl.android.bot.stateful.projects.Project
import com.zoffl.android.bot.stateful.projects.ProjectChats
import com.zoffl.android.bot.stateful.projects.ProjectSessionRegistry
import com.zoffl.android.bot.stateful.projects.projectCwd
import com.zoffl.android.bot.stateful.schedule.CronExpression
import com.zoffl.android.bot.stateful.schedule.ScheduleTasks
import com.zoffl.android.bot.stateful.schedule.TaskReference
import com.zoffl.android.bot.stateful.schedule.canonicalScheduleDirectory
import com.zoffl.android.bot.stateful.search.DefaultSearchEngineFailure
import com.zoffl.android.bot.stateful.search.StoredWebSearch
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.flatMap
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.map
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

private val ALLOWED_SCHEDULE_ROOTS = setOf("/workspace", "/projects", "/root", "/tmp")

class DeviceCommandRouter(
    private val search: StoredWebSearch,
    private val notifications: UserNotifications,
    private val projects: ProjectChats,
    private val schedules: ScheduleTasks,
    private val alarms: AndroidScheduleAlarms,
    private val conversations: ProjectSessionRegistry,
    private val deviceControl: AndroidDeviceControl,
    private val hiddenApps: HiddenApps,
    private val analytics: AppAnalytics,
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

    private suspend fun executeNotification(requestId: String, cwd: String?, op: IncomingDeviceOperation.Authorized): Result<DeviceResult, DeviceError>? =
        if (op is IncomingDeviceOperation.Notification) postNotification(requestId, op, cwd) else null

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

    private suspend fun executeScheduleListOperation(op: IncomingDeviceOperation.Authorized): Result<DeviceResult, DeviceError>? =
        if (op is IncomingDeviceOperation.ScheduleList) listSchedules() else null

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
        DeviceResult.Apps(limitItems(apps, op.limit))
    }

    private fun <T> limitItems(items: List<T>, limit: Int?): List<T> =
        if (limit != null) items.take(limit) else items

    private suspend fun listProjects(): Result<DeviceResult, DeviceError> = when (val result = projects.listProjects()) {
        is Result.Failure -> invalid(result.error)
        is Result.Success -> Result.Success(DeviceResult.Projects(result.value.map(::toProjectItem)))
    }

    private suspend fun createProject(op: IncomingDeviceOperation.CreateProject): Result<DeviceResult, DeviceError> =
        when (val result = projects.create(op.name, op.folder)) {
            is Result.Failure -> invalid(result.error)
            is Result.Success -> Result.Success(DeviceResult.ProjectCreated(toProjectItem(result.value))).also { analytics.log(CoreAppEvent.BotCreated) }
        }

    private suspend fun deleteProject(op: IncomingDeviceOperation.DeleteProject): Result<DeviceResult, DeviceError> =
        when (val result = projects.delete(op.folder)) {
            is Result.Failure -> invalid(result.error)
            is Result.Success -> Result.Success(DeviceResult.ProjectDeleted(op.folder)).also { analytics.log(CoreAppEvent.BotDeleted) }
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
        return Result.Success(DeviceResult.ScheduleListResult(tasks.map(::toTaskItem), allowed))
    }

    private suspend fun removeSchedule(reference: String, delete: Boolean): Result<DeviceResult, DeviceError> {
        val id = TaskReference.decode(reference) ?: return invalid("id must be a canonical task reference.")
        val outcome = if (delete) schedules.delete(id) else schedules.cancel(id)
        outcome.getOrElse { return invalid(it) }
        analytics.log(scheduleRemovalEvent(delete))
        return Result.Success(DeviceResult.ScheduleRemoved(reference, delete))
    }

    private fun scheduleRemovalEvent(delete: Boolean): ScheduleAppEvent =
        if (delete) ScheduleAppEvent.ScheduledTaskDeleted else ScheduleAppEvent.ScheduledTaskCancelled

    private suspend fun addSchedule(requestId: String, op: IncomingDeviceOperation.ScheduleAdd): Result<DeviceResult, DeviceError> =
        when (val existing = findExistingSchedule(requestId)) {
            is Result.Failure -> existing
            is Result.Success -> addOrReturnExisting(requestId, existing.value, op)
        }

    private suspend fun findExistingSchedule(requestId: String): Result<ScheduledTask?, DeviceError> {
        val tasks = schedules.tasks().getOrElse { return invalid(it) }
        return Result.Success(findTaskByRequestId(tasks, requestId))
    }

    private fun findTaskByRequestId(tasks: List<ScheduledTask>, requestId: String): ScheduledTask? {
        for (task in tasks) {
            if (task.requestId == requestId) return task
        }
        return null
    }

    private suspend fun addOrReturnExisting(
        requestId: String,
        existing: ScheduledTask?,
        op: IncomingDeviceOperation.ScheduleAdd,
    ): Result<DeviceResult, DeviceError> {
        if (existing != null) return Result.Success(DeviceResult.ScheduleAdded(toTaskItem(existing)))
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
        val resolved = resolveTaskSchedule(args).getOrElse { return Result.Failure(it) }
        validateScheduleActionAndLimits(args).handleFailure { return Result.Failure(it) }
        return persistSchedule(requestId, args, cwd, resolved.first, resolved.second)
    }

    private fun validateScheduleDirectory(rawCwd: String): Result<String, DeviceError> {
        if (!isValidRawDirectory(rawCwd)) {
            return invalid("cwd must be an absolute Linux path without dot segments.")
        }
        val cwd = canonicalScheduleDirectory(rawCwd)
        if (!conversations.acceptsDirectory(cwd)) return invalid("The project is unavailable.")
        if (!isAllowedScheduleRoot(cwd)) {
            return invalid("cwd must be inside /workspace, /projects, /root or /tmp.")
        }
        return Result.Success(cwd)
    }

    private fun isValidRawDirectory(rawCwd: String): Boolean =
        rawCwd.length <= 4096 && rawCwd.startsWith('/') && isCleanLinuxPath(rawCwd)

    private fun isCleanLinuxPath(rawCwd: String): Boolean =
        '\\' !in rawCwd && !hasDotSegment(rawCwd)

    private fun hasDotSegment(path: String): Boolean {
        for (segment in path.split('/')) {
            if (segment == ".." || segment == ".") return true
        }
        return false
    }

    private fun isAllowedScheduleRoot(cwd: String): Boolean {
        if (!cwd.startsWith('/')) return false
        return topScheduleRoot(cwd) in ALLOWED_SCHEDULE_ROOTS
    }

    private fun topScheduleRoot(cwd: String): String =
        "/" + cwd.substring(1).substringBefore('/')

    private fun resolveTaskSchedule(
        args: IncomingDeviceOperation.ScheduleAddArgs,
    ): Result<Pair<TaskSchedule, Instant>, DeviceError> {
        val at = args.at
        val cron = args.cron
        if (!hasSingleScheduleTrigger(at, cron)) return invalid("Choose exactly one of at or cron.")
        val now = alarms.currentTime()
        return if (at != null) resolveAtSchedule(at, now) else resolveCronSchedule(cron!!, args.timezone, now)
    }

    private fun hasSingleScheduleTrigger(at: String?, cron: String?): Boolean = (at == null) != (cron == null)

    private fun resolveAtSchedule(at: String, now: Instant): Result<Pair<TaskSchedule, Instant>, DeviceError> {
        val time = parseScheduleTimestamp(at).getOrElse { return Result.Failure(it) }
        if (time <= now) return invalid("at must be a future timestamp with an offset.")
        return Result.Success(TaskSchedule.At(time.toString()) to time)
    }

    private fun parseScheduleTimestamp(at: String): Result<Instant, DeviceError> =
        captureResult({ DeviceError("invalid_arguments", it.message ?: "Invalid timestamp.") }) {
            OffsetDateTime.parse(at).toInstant()
        }

    private fun resolveCronSchedule(
        expr: String,
        timezone: String?,
        now: Instant,
    ): Result<Pair<TaskSchedule, Instant>, DeviceError> {
        val zone = parseScheduleTimezone(timezone).getOrElse { return Result.Failure(it) }
        return computeCronSchedule(expr, zone, now)
    }

    private fun parseScheduleTimezone(timezone: String?): Result<ZoneId, DeviceError> =
        captureResult(::invalidTimezoneError) {
            ZoneId.of(resolveTimezoneId(timezone))
        }

    private fun invalidTimezoneError(error: Exception): DeviceError =
        DeviceError("invalid_arguments", error.message ?: "Invalid timezone.")

    private fun resolveTimezoneId(timezone: String?): String =
        timezone ?: ZoneId.systemDefault().id

    private fun computeCronSchedule(
        expr: String,
        zone: ZoneId,
        now: Instant,
    ): Result<Pair<TaskSchedule, Instant>, DeviceError> {
        if (expr.length > 256) return invalid("Cron is too long.")
        val cron = CronExpression.create(expr).getOrElse { return invalid(it) }
        return nextCronOccurrence(expr, cron, zone, now)
    }

    private fun nextCronOccurrence(
        expr: String,
        cron: CronExpression,
        zone: ZoneId,
        now: Instant,
    ): Result<Pair<TaskSchedule, Instant>, DeviceError> {
        val next = cron.next(now, zone).getOrElse { return invalid(it) }
        return Result.Success(TaskSchedule.Cron(expr, zone.id) to next)
    }

    private fun validateScheduleActionAndLimits(args: IncomingDeviceOperation.ScheduleAddArgs): Result<Unit, DeviceError> {
        validateScheduleAction(args.action).handleFailure { return Result.Failure(it) }
        return validateScheduleLimits(args.timeoutSeconds, args.name)
    }

    private fun validateScheduleAction(action: TaskAction): Result<Unit, DeviceError> = when (action) {
        is TaskAction.Pi -> validateScheduleText(action.prompt, "Invalid ${BuildConfig.APP_NAME} prompt.")
        is TaskAction.Shell -> validateScheduleText(action.command, "Invalid shell command.")
        is TaskAction.AndroidIntent -> DeviceActions.validateIntent(action.intent)
    }

    private fun validateScheduleText(text: String, errorMessage: String): Result<Unit, DeviceError> =
        if (text.isBlank() || text.length > 32768) invalid(errorMessage) else Result.Success(Unit)

    private fun validateScheduleLimits(timeoutSeconds: Long, name: String?): Result<Unit, DeviceError> {
        if (timeoutSeconds !in 1L..3600L) return invalid("timeoutSeconds must be between 1 and 3600.")
        if (isNameTooLong(name)) return invalid("Task name is too long.")
        return Result.Success(Unit)
    }

    private fun isNameTooLong(name: String?): Boolean {
        val text = name ?: return false
        return exceedsMaxNameLength(text)
    }

    private fun exceedsMaxNameLength(name: String): Boolean = name.length > 256

    private suspend fun persistSchedule(
        requestId: String,
        args: IncomingDeviceOperation.ScheduleAddArgs,
        cwd: String,
        schedule: TaskSchedule,
        next: Instant,
    ): Result<DeviceResult, DeviceError> =
        when (val result = schedules.add(requestId, args.name, schedule, args.action, cwd, args.timeoutSeconds, next)) {
            is Result.Success -> Result.Success(DeviceResult.ScheduleAdded(toTaskItem(result.value)))
                .also { analytics.log(ScheduleAppEvent.ScheduledTaskCreated(schedule, args.action)) }
            is Result.Failure -> scheduleAddFailure(result.error)
        }

    private suspend fun scheduleAddFailure(error: String): Result<DeviceResult, DeviceError> {
        if (error != ScheduleTasks.EXACT_ALARM_REQUIRED) return invalid(error)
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

    private fun projectFolderFromCwd(cwd: String?): String? {
        if (cwd == null || !cwd.startsWith("/projects/")) return null
        return cwd.removePrefix("/projects/").substringBefore('/')
    }

    private suspend fun verifyNotificationFolder(target: String, explicitBot: Boolean): Result<String?, DeviceError> {
        val exists = projects.hasProject(target).getOrElse { return Result.Failure(DeviceError("notification_failed", it)) }
        return selectNotificationFolder(target, exists, explicitBot)
    }

    private fun selectNotificationFolder(target: String, exists: Boolean, explicitBot: Boolean): Result<String?, DeviceError> {
        if (exists) return Result.Success(target)
        return if (explicitBot) Result.Failure(DeviceError("unknown_bot", "No bot has folder $target.")) else Result.Success(null)
    }

    private fun notificationError(failure: NotificationFailure): DeviceError = when (failure) {
        NotificationFailure.PermissionRequired -> DeviceError("permission_required", "Allow ${BuildConfig.APP_NAME} notifications in Android Settings.")
        is NotificationFailure.Failed -> DeviceError("notification_failed", failure.message)
    }

    private fun toProjectItem(project: Project) = DeviceProjectItem(project.folder, project.name, project.folder, projectCwd(project))

    private fun toTaskItem(task: ScheduledTask) = DeviceTaskItem(
        TaskReference.encode(task.id), task.name, task.schedule, task.action, task.cwd, task.timeoutSeconds, task.status, task.nextRunAt, task.lastRun, task.priorRuns,
    )

    private fun invalid(message: String) = Result.Failure(DeviceError("invalid_arguments", message))
}
