package com.zoffl.android.bot.service.device

import com.zoffl.android.bot.BuildConfig
import com.zoffl.android.bot.gateway.device.DeviceActions
import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.gateway.device.DeviceTaskItem
import com.zoffl.android.bot.gateway.device.IncomingDeviceOperation
import com.zoffl.android.bot.gateway.schedule.ScheduledTask
import com.zoffl.android.bot.gateway.schedule.TaskAction
import com.zoffl.android.bot.gateway.schedule.TaskSchedule
import com.zoffl.android.bot.stateful.schedule.CronExpression
import com.zoffl.android.bot.stateful.schedule.TaskReference
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.handleFailure
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId

private val ALLOWED_SCHEDULE_ROOTS = setOf("/workspace", "/projects", "/root", "/tmp")

fun findTaskByRequestId(tasks: List<ScheduledTask>, requestId: String): ScheduledTask? =
    tasks.firstOrNull { it.requestId == requestId }

fun isValidRawScheduleDirectory(rawCwd: String): Boolean =
    rawCwd.length <= 4096 && rawCwd.startsWith('/') && isCleanLinuxPath(rawCwd)

private fun isCleanLinuxPath(rawCwd: String): Boolean =
    '\\' !in rawCwd && !hasDotSegment(rawCwd)

private fun hasDotSegment(path: String): Boolean {
    for (segment in path.split('/')) {
        if (segment == ".." || segment == ".") return true
    }
    return false
}

fun isAllowedScheduleRoot(cwd: String): Boolean =
    cwd.startsWith('/') && ("/" + cwd.substring(1).substringBefore('/')) in ALLOWED_SCHEDULE_ROOTS

fun resolveTaskSchedule(
    args: IncomingDeviceOperation.ScheduleAddArgs,
    now: Instant,
): Result<Pair<TaskSchedule, Instant>, DeviceError> {
    val at = args.at
    val cron = args.cron
    if ((at == null) == (cron == null)) return invalidDeviceArguments("Choose exactly one of at or cron.")
    return if (at != null) resolveAtSchedule(at, now) else resolveCronSchedule(cron!!, args.timezone, now)
}

private fun resolveAtSchedule(at: String, now: Instant): Result<Pair<TaskSchedule, Instant>, DeviceError> {
    val time = parseScheduleTimestamp(at).getOrElse { return Result.Failure(it) }
    if (time <= now) return invalidDeviceArguments("at must be a future timestamp with an offset.")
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
    captureResult({ DeviceError("invalid_arguments", it.message ?: "Invalid timezone.") }) {
        ZoneId.of(timezone ?: ZoneId.systemDefault().id)
    }

private fun computeCronSchedule(
    expr: String,
    zone: ZoneId,
    now: Instant,
): Result<Pair<TaskSchedule, Instant>, DeviceError> {
    if (expr.length > 256) return invalidDeviceArguments("Cron is too long.")
    val cron = CronExpression.create(expr).getOrElse { return invalidDeviceArguments(it) }
    val next = cron.next(now, zone).getOrElse { return invalidDeviceArguments(it) }
    return Result.Success(TaskSchedule.Cron(expr, zone.id) to next)
}

fun validateScheduleActionAndLimits(args: IncomingDeviceOperation.ScheduleAddArgs): Result<Unit, DeviceError> {
    validateScheduleAction(args.action).handleFailure { return Result.Failure(it) }
    return validateScheduleLimits(args.timeoutSeconds, args.name)
}

private fun validateScheduleAction(action: TaskAction): Result<Unit, DeviceError> = when (action) {
    is TaskAction.Pi -> validateScheduleText(action.prompt, "Invalid ${BuildConfig.APP_NAME} prompt.")
    is TaskAction.Shell -> validateScheduleText(action.command, "Invalid shell command.")
    is TaskAction.AndroidIntent -> DeviceActions.validateIntent(action.intent)
}

private fun validateScheduleText(text: String, errorMessage: String): Result<Unit, DeviceError> =
    if (text.isBlank() || text.length > 32768) invalidDeviceArguments(errorMessage) else Result.Success(Unit)

private fun validateScheduleLimits(timeoutSeconds: Long, name: String?): Result<Unit, DeviceError> {
    if (timeoutSeconds !in 1L..3600L) return invalidDeviceArguments("timeoutSeconds must be between 1 and 3600.")
    if (isNameTooLong(name)) return invalidDeviceArguments("Task name is too long.")
    return Result.Success(Unit)
}

private fun isNameTooLong(name: String?): Boolean = (name?.length ?: 0) > 256

fun toDeviceTaskItem(task: ScheduledTask): DeviceTaskItem = DeviceTaskItem(
    TaskReference.encode(task.id),
    task.name,
    task.schedule,
    task.action,
    task.cwd,
    task.timeoutSeconds,
    task.status,
    task.nextRunAt,
    task.lastRun,
    task.priorRuns,
)
