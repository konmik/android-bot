package com.zoffl.mybot.schedule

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

class CronExpression(expression: String) {
    private val parts = expression.trim().split(Regex("\\s+"))
    private val minutes: Set<Int>
    private val hours: Set<Int>
    private val days: Set<Int>
    private val months: Set<Int>
    private val weekdays: Set<Int>

    init {
        require(parts.size == 5) { "Cron requires five numeric fields." }
        minutes = field(parts[0], 0, 59)
        hours = field(parts[1], 0, 23)
        days = field(parts[2], 1, 31)
        months = field(parts[3], 1, 12)
        weekdays = field(parts[4], 0, 7).map { it % 7 }.toSet()
    }

    fun next(after: Instant, zone: ZoneId): Instant {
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
                candidates.minOrNull()?.let { return it }
            }
            date = date.plusDays(1)
        }
        throw IllegalArgumentException("Cron has no occurrence in the next eight years.")
    }

    private fun matches(date: LocalDate): Boolean {
        if (date.monthValue !in months) return false
        val dom = date.dayOfMonth in days
        val dow = date.dayOfWeek.value % 7 in weekdays
        return if (parts[2].startsWith('*') || parts[4].startsWith('*')) dom && dow else dom || dow
    }

    private fun field(text: String, minimum: Int, maximum: Int): Set<Int> {
        val values = mutableSetOf<Int>()
        for (part in text.split(',')) {
            val stepParts = part.split('/')
            require(stepParts.size in 1..2) { "Invalid cron step." }
            val step = if (stepParts.size == 2) stepParts[1].toIntOrNull() else 1
            require(step != null && step in 1..maximum + 1) { "Invalid cron step." }
            val range = stepParts[0].split('-')
            val start: Int
            val end: Int
            if (stepParts[0] == "*") {
                start = minimum
                end = maximum
            } else {
                require(range.size in 1..2) { "Invalid cron range." }
                start = range[0].toIntOrNull() ?: throw IllegalArgumentException("Cron fields must be numeric.")
                end = if (range.size == 2) range[1].toIntOrNull() ?: throw IllegalArgumentException("Invalid cron range.") else if (stepParts.size == 2) maximum else start
            }
            require(start in minimum..maximum && end in start..maximum) { "Cron field is out of range." }
            values.addAll(start..end step step)
        }
        require(values.isNotEmpty()) { "Empty cron field." }
        return values
    }
}
