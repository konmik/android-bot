package com.zoffl.android.bot.handler.device

import com.zoffl.android.bot.BuildConfig
import com.zoffl.android.bot.analytics.AppAnalytics
import com.zoffl.android.bot.analytics.ScheduleAppEvent
import com.zoffl.android.bot.gateway.device.DeviceActions
import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.gateway.device.DeviceResult
import com.zoffl.android.bot.gateway.device.DeviceTaskItem
import com.zoffl.android.bot.gateway.device.IncomingDeviceOperation
import com.zoffl.android.bot.gateway.schedule.AndroidScheduleAlarms
import com.zoffl.android.bot.gateway.schedule.ScheduledTask
import com.zoffl.android.bot.gateway.schedule.TaskAction
import com.zoffl.android.bot.gateway.schedule.TaskSchedule
import com.zoffl.android.bot.stateful.projects.ProjectSessionRegistry
import com.zoffl.android.bot.stateful.schedule.CronExpression
import com.zoffl.android.bot.stateful.schedule.ScheduleTasks
import com.zoffl.android.bot.stateful.schedule.TaskReference
import com.zoffl.android.bot.stateful.schedule.canonicalScheduleDirectory
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.log
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId

private val ALLOWED_SCHEDULE_ROOTS = setOf("/workspace", "/projects", "/root", "/tmp")

private data class ValidatedScheduleAdd(
    val args: IncomingDeviceOperation.ScheduleAddArgs,
    val cwd: String,
    val schedule: TaskSchedule,
    val next: Instant,
)

class ScheduleCommandHandler(
    private val schedules: ScheduleTasks,
    private val alarms: AndroidScheduleAlarms,
    private val conversations: ProjectSessionRegistry,
    private val analytics: AppAnalytics,
) {
    suspend fun readStatus(): Result<DeviceResult, DeviceError> = when (val result = alarms.access()) {
        is Result.Failure -> Result.Failure(DeviceError("schedule_failed", result.error))
        is Result.Success -> Result.Success(DeviceResult.ScheduleAccessResult(result.value))
    }

    suspend fun list(): Result<DeviceResult, DeviceError> {
        val tasks = schedules.tasks().getOrElse { return Result.Failure(DeviceError("schedule_failed", it)) }
        val allowed = alarms.canSchedule().getOrElse { return Result.Failure(DeviceError("schedule_failed", it)) }
        return Result.Success(DeviceResult.ScheduleListResult(tasks.map(::toTaskItem), allowed))
    }

    suspend fun add(requestId: String, op: IncomingDeviceOperation.ScheduleAdd): Result<DeviceResult, DeviceError> =
        when (val validated = parseAndValidateScheduleAdd(op)) {
            is Result.Success -> persistValidatedSchedule(requestId, validated.value)
            is Result.Failure -> findExistingScheduleOrFail(requestId, validated.error)
        }

    suspend fun cancel(reference: String): Result<DeviceResult, DeviceError> {
        val id = decodeTaskId(reference).getOrElse { return Result.Failure(it) }
        schedules.cancel(id).getOrElse { return invalidArguments(it) }
        analytics.log(ScheduleAppEvent.ScheduledTaskCancelled).handleFailure { log { it } }
        return Result.Success(DeviceResult.ScheduleRemoved(reference, deleted = false))
    }

    suspend fun delete(reference: String): Result<DeviceResult, DeviceError> {
        val id = decodeTaskId(reference).getOrElse { return Result.Failure(it) }
        schedules.delete(id).getOrElse { return invalidArguments(it) }
        analytics.log(ScheduleAppEvent.ScheduledTaskDeleted).handleFailure { log { it } }
        return Result.Success(DeviceResult.ScheduleRemoved(reference, deleted = true))
    }

    private fun decodeTaskId(reference: String): Result<String, DeviceError> =
        TaskReference.decode(reference)?.let { Result.Success(it) }
            ?: invalidArguments("id must be a canonical task reference.")

    private suspend fun findExistingScheduleOrFail(
        requestId: String,
        failure: DeviceError,
    ): Result<DeviceResult, DeviceError> {
        val existing = schedules.findByRequestId(requestId).getOrElse { return Result.Failure(failure) }
        return if (existing != null) Result.Success(DeviceResult.ScheduleAdded(toTaskItem(existing)))
        else Result.Failure(failure)
    }

    private fun parseAndValidateScheduleAdd(op: IncomingDeviceOperation.ScheduleAdd): Result<ValidatedScheduleAdd, DeviceError> {
        val args = op.parsed.getOrElse { return Result.Failure(it) }
        val cwd = validateScheduleDirectory(args.cwd).getOrElse { return Result.Failure(it) }
        val [schedule, next] = resolveTaskSchedule(args).getOrElse { return Result.Failure(it) }
        validateScheduleAction(args.action).handleFailure { return Result.Failure(it) }
        validateScheduleLimits(args.timeoutSeconds, args.name).handleFailure { return Result.Failure(it) }
        return Result.Success(ValidatedScheduleAdd(args, cwd, schedule, next))
    }

    private fun validateScheduleDirectory(rawCwd: String): Result<String, DeviceError> {
        if (!isValidRawDirectory(rawCwd)) {
            return invalidArguments("cwd must be an absolute Linux path without dot segments.")
        }
        val cwd = canonicalScheduleDirectory(rawCwd)
        if (!conversations.acceptsDirectory(cwd)) return invalidArguments("The project is unavailable.")
        if (!isAllowedScheduleRoot(cwd)) {
            return invalidArguments("cwd must be inside /workspace, /projects, /root or /tmp.")
        }
        return Result.Success(cwd)
    }

    private fun isValidRawDirectory(rawCwd: String): Boolean =
        rawCwd.length <= 4096 && rawCwd.startsWith('/') && '\\' !in rawCwd && !hasDotSegment(rawCwd)

    private fun hasDotSegment(path: String): Boolean =
        path.split('/').any { it == ".." || it == "." }

    private fun isAllowedScheduleRoot(cwd: String): Boolean =
        cwd.startsWith('/') && "/" + cwd.substring(1).substringBefore('/') in ALLOWED_SCHEDULE_ROOTS

    private fun resolveTaskSchedule(
        args: IncomingDeviceOperation.ScheduleAddArgs,
    ): Result<Pair<TaskSchedule, Instant>, DeviceError> {
        val at = args.at
        val cron = args.cron
        if ((at == null) == (cron == null)) return invalidArguments("Choose exactly one of at or cron.")
        val now = alarms.currentTime()
        return if (at != null) resolveAtSchedule(at, now) else resolveCronSchedule(cron!!, args.timezone, now)
    }

    private fun resolveAtSchedule(at: String, now: Instant): Result<Pair<TaskSchedule, Instant>, DeviceError> {
        val time = parseScheduleTimestamp(at).getOrElse { return Result.Failure(it) }
        if (time <= now) return invalidArguments("at must be a future timestamp with an offset.")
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
        if (expr.length > 256) return invalidArguments("Cron is too long.")
        val cron = CronExpression.create(expr).getOrElse { return invalidArguments(it) }
        val next = cron.next(now, zone).getOrElse { return invalidArguments(it) }
        return Result.Success(TaskSchedule.Cron(expr, zone.id) to next)
    }

    private fun parseScheduleTimezone(timezone: String?): Result<ZoneId, DeviceError> =
        captureResult({ DeviceError("invalid_arguments", it.message ?: "Invalid timezone.") }) {
            ZoneId.of(timezone ?: ZoneId.systemDefault().id)
        }

    private fun validateScheduleAction(action: TaskAction): Result<Unit, DeviceError> = when (action) {
        is TaskAction.Pi -> validateScheduleText(action.prompt, "Invalid ${BuildConfig.APP_NAME} prompt.")
        is TaskAction.Shell -> validateScheduleText(action.command, "Invalid shell command.")
        is TaskAction.AndroidIntent -> DeviceActions.validateIntent(action.intent)
    }

    private fun validateScheduleText(text: String, errorMessage: String): Result<Unit, DeviceError> =
        if (text.isBlank() || text.length > 32768) invalidArguments(errorMessage) else Result.Success(Unit)

    private fun validateScheduleLimits(timeoutSeconds: Long, name: String?): Result<Unit, DeviceError> {
        if (timeoutSeconds !in 1L..3600L) return invalidArguments("timeoutSeconds must be between 1 and 3600.")
        if (name != null && name.length > 256) return invalidArguments("Task name is too long.")
        return Result.Success(Unit)
    }

    private suspend fun persistValidatedSchedule(
        requestId: String,
        validated: ValidatedScheduleAdd,
    ): Result<DeviceResult, DeviceError> =
        when (val result = schedules.add(requestId, validated.args.name, validated.schedule, validated.args.action, validated.cwd, validated.args.timeoutSeconds, validated.next)) {
            is Result.Success -> Result.Success(DeviceResult.ScheduleAdded(toTaskItem(result.value)))
                .also { analytics.log(ScheduleAppEvent.ScheduledTaskCreated(validated.schedule, validated.args.action)).handleFailure { log { it } } }
            is Result.Failure -> scheduleAddFailure(result.error)
        }

    private suspend fun scheduleAddFailure(error: String): Result<DeviceResult, DeviceError> {
        if (error != ScheduleTasks.EXACT_ALARM_REQUIRED) return invalidArguments(error)
        val access = alarms.access().getOrElse { null }
        return Result.Failure(
            DeviceError(
                "permission_required",
                "Enable Alarms & reminders for ${BuildConfig.APP_NAME} before scheduling tasks.",
                access,
            ),
        )
    }

    private fun toTaskItem(task: ScheduledTask) = DeviceTaskItem(
        TaskReference.encode(task.id), task.name, task.schedule, task.action, task.cwd, task.timeoutSeconds, task.status, task.nextRunAt, task.lastRun, task.priorRuns,
    )

    private fun invalidArguments(message: String) = Result.Failure(DeviceError("invalid_arguments", message))
}
