package com.zoffl.mybot.stateful.schedule

import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.getOrElse
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

@Serializable
sealed interface TaskSchedule {
    @Serializable @SerialName("at") data class At(val at: String) : TaskSchedule
    @Serializable @SerialName("cron") data class Cron(val cron: String, val timezone: String) : TaskSchedule
}

@Serializable
sealed interface TaskAction {
    @Serializable @SerialName("pi") data class Pi(val prompt: String) : TaskAction
    @Serializable @SerialName("shell") data class Shell(val command: String) : TaskAction
    @Serializable @SerialName("intent") data class AndroidIntent(val intent: JsonObject) : TaskAction
}

@Serializable
data class TaskRun(
    val id: String,
    val due: String,
    val startedAt: String,
    val status: String = "running",
    val finishedAt: String? = null,
    val output: String? = null,
    val error: String? = null,
    val sessionId: String? = null,
)

@Serializable
data class ScheduledTask(
    val id: String,
    val name: String? = null,
    val schedule: TaskSchedule,
    val action: TaskAction,
    val cwd: String,
    val timeoutSeconds: Long = 300,
    val generation: String,
    val requestId: String,
    val status: String = "scheduled",
    val nextRunAt: String? = null,
    val lastRun: TaskRun? = null,
    val priorRuns: List<TaskRun> = emptyList(),
)

fun canonicalScheduleDirectory(cwd: String): String =
    "/" + cwd.split('/').filter(String::isNotEmpty).joinToString("/")

class CronExpression private constructor(
    private val parts: List<String>, private val minutes: Set<Int>, private val hours: Set<Int>,
    private val days: Set<Int>, private val months: Set<Int>, private val weekdays: Set<Int>,
) {
    fun next(after: Instant, zone: ZoneId): Result<Instant, String> {
        return captureResult({ it.message ?: "Invalid cron date." }) {
        val first = after.atZone(zone).toLocalDate()
        var date = first
        val limit = first.plusYears(8)
        while (!date.isAfter(limit)) {
            if (matches(date)) {
                val candidates = mutableListOf<Instant>()
                for (hour in hours) for (minute in minutes) {
                    val local = date.atTime(hour, minute)
                    for (offset in zone.rules.getValidOffsets(local)) {
                        val instant = local.toInstant(offset)
                        if (instant > after) candidates.add(instant)
                    }
                }
                candidates.minOrNull()?.let { return Result.Success(it) }
            }
            date = date.plusDays(1)
        }
        return Result.Failure("Cron has no occurrence in the next eight years.")
        }
    }

    private fun matches(date: LocalDate): Boolean {
        if (date.monthValue !in months) return false
        val dom = date.dayOfMonth in days
        val dow = date.dayOfWeek.value % 7 in weekdays
        return if (parts[2].startsWith('*') || parts[4].startsWith('*')) dom && dow else dom || dow
    }

    companion object {
        fun create(expression: String): Result<CronExpression, String> {
            val parts = expression.trim().split(Regex("\\s+"))
            if (parts.size != 5) return Result.Failure("Cron requires five numeric fields.")
            val minutes = field(parts[0], 0, 59).getOrElse { return Result.Failure(it) }
            val hours = field(parts[1], 0, 23).getOrElse { return Result.Failure(it) }
            val days = field(parts[2], 1, 31).getOrElse { return Result.Failure(it) }
            val months = field(parts[3], 1, 12).getOrElse { return Result.Failure(it) }
            val weekdays = field(parts[4], 0, 7).getOrElse { return Result.Failure(it) }.map { it % 7 }.toSet()
            return Result.Success(CronExpression(parts, minutes, hours, days, months, weekdays))
        }

        private fun field(text: String, minimum: Int, maximum: Int): Result<Set<Int>, String> {
            val values = mutableSetOf<Int>()
            for (part in text.split(',')) {
                val stepParts = part.split('/')
                if (stepParts.size !in 1..2) return Result.Failure("Invalid cron step.")
                val step = if (stepParts.size == 2) stepParts[1].toIntOrNull() else 1
                if (step == null || step !in 1..maximum + 1) return Result.Failure("Invalid cron step.")
                val range = stepParts[0].split('-')
                val start: Int
                val end: Int
                if (stepParts[0] == "*") { start = minimum; end = maximum }
                else {
                    if (range.size !in 1..2) return Result.Failure("Invalid cron range.")
                    start = range[0].toIntOrNull() ?: return Result.Failure("Cron fields must be numeric.")
                    end = if (range.size == 2) range[1].toIntOrNull() ?: return Result.Failure("Invalid cron range.") else if (stepParts.size == 2) maximum else start
                }
                if (start !in minimum..maximum || end !in start..maximum) return Result.Failure("Cron field is out of range.")
                values.addAll(start..end step step)
            }
            if (values.isEmpty()) return Result.Failure("Empty cron field.")
            return Result.Success(values)
        }
    }
}
