package com.zoffl.android.bot.stateful.schedule

import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.flatMap
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.map
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

fun canonicalScheduleDirectory(cwd: String): String =
    "/" + cwd.split('/').filter(String::isNotEmpty).joinToString("/")

class CronExpression private constructor(
    private val parts: List<String>,
    private val minutes: Set<Int>,
    private val hours: Set<Int>,
    private val days: Set<Int>,
    private val months: Set<Int>,
    private val weekdays: Set<Int>,
) {
    fun next(after: Instant, zone: ZoneId): Result<Instant, String> =
        captureResult(::cronDateError) { findNextInstant(after, zone) }.flatMap(::requireOccurrence)

    private fun cronDateError(error: Exception): String = error.message ?: "Invalid cron date."

    private fun requireOccurrence(instant: Instant?): Result<Instant, String> =
        if (instant != null) Result.Success(instant) else Result.Failure("Cron has no occurrence in the next eight years.")

    private fun findNextInstant(after: Instant, zone: ZoneId): Instant? {
        val first = after.atZone(zone).toLocalDate()
        var date = first
        val limit = first.plusYears(8)
        while (!date.isAfter(limit)) {
            val found = earliestOnDate(date, after, zone)
            if (found != null) return found
            date = date.plusDays(1)
        }
        return null
    }

    private fun earliestOnDate(date: LocalDate, after: Instant, zone: ZoneId): Instant? {
        if (!matches(date)) return null
        val candidates = mutableListOf<Instant>()
        for (hour in hours) {
            collectHourCandidates(date, hour, after, zone, candidates)
        }
        return candidates.minOrNull()
    }

    private fun collectHourCandidates(
        date: LocalDate,
        hour: Int,
        after: Instant,
        zone: ZoneId,
        candidates: MutableList<Instant>,
    ) {
        for (minute in minutes) {
            collectMinuteCandidates(date, hour, minute, after, zone, candidates)
        }
    }

    private fun collectMinuteCandidates(
        date: LocalDate,
        hour: Int,
        minute: Int,
        after: Instant,
        zone: ZoneId,
        candidates: MutableList<Instant>,
    ) {
        val local = date.atTime(hour, minute)
        for (offset in zone.rules.getValidOffsets(local)) {
            val instant = local.toInstant(offset)
            if (instant > after) candidates.add(instant)
        }
    }

    private fun matches(date: LocalDate): Boolean {
        if (date.monthValue !in months) return false
        return matchesDay(date)
    }

    private fun matchesDay(date: LocalDate): Boolean {
        val dom = date.dayOfMonth in days
        val dow = date.dayOfWeek.value % 7 in weekdays
        return if (hasWildcardDay()) dom && dow else dom || dow
    }

    private fun hasWildcardDay(): Boolean = parts[2].startsWith('*') || parts[4].startsWith('*')

    companion object {
        fun create(expression: String): Result<CronExpression, String> {
            val parts = expression.trim().split(Regex("\\s+"))
            if (parts.size != 5) return Result.Failure("Cron requires five numeric fields.")
            return parseExpressionParts(parts)
        }

        private fun parseExpressionParts(parts: List<String>): Result<CronExpression, String> {
            val minutes = field(parts[0], 0, 59).getOrElse { return Result.Failure(it) }
            val hours = field(parts[1], 0, 23).getOrElse { return Result.Failure(it) }
            return parseDateFields(parts, minutes, hours)
        }

        private fun parseDateFields(
            parts: List<String>,
            minutes: Set<Int>,
            hours: Set<Int>,
        ): Result<CronExpression, String> {
            val days = field(parts[2], 1, 31).getOrElse { return Result.Failure(it) }
            val months = field(parts[3], 1, 12).getOrElse { return Result.Failure(it) }
            val weekdays = parseWeekdays(parts[4]).getOrElse { return Result.Failure(it) }
            return Result.Success(CronExpression(parts, minutes, hours, days, months, weekdays))
        }

        private fun parseWeekdays(text: String): Result<Set<Int>, String> =
            field(text, 0, 7).map { raw -> raw.map { it % 7 }.toSet() }

        private fun field(text: String, minimum: Int, maximum: Int): Result<Set<Int>, String> {
            val values = mutableSetOf<Int>()
            for (part in text.split(',')) {
                val progression = parseFieldPart(part, minimum, maximum).getOrElse { return Result.Failure(it) }
                values.addAll(progression)
            }
            return if (values.isEmpty()) Result.Failure("Empty cron field.") else Result.Success(values)
        }

        private fun parseFieldPart(part: String, minimum: Int, maximum: Int): Result<IntProgression, String> {
            val stepParts = part.split('/')
            val step = parseStep(stepParts, maximum).getOrElse { return Result.Failure(it) }
            val bounds = parseBounds(stepParts[0], stepParts.size == 2, minimum, maximum).getOrElse { return Result.Failure(it) }
            return buildProgression(bounds.first, bounds.second, step, minimum, maximum)
        }

        private fun parseStep(stepParts: List<String>, maximum: Int): Result<Int, String> {
            if (stepParts.size == 1) return Result.Success(1)
            if (stepParts.size != 2) return Result.Failure("Invalid cron step.")
            return validateStep(stepParts[1].toIntOrNull(), maximum)
        }

        private fun validateStep(step: Int?, maximum: Int): Result<Int, String> {
            if (step == null || step < 1 || step > maximum + 1) return Result.Failure("Invalid cron step.")
            return Result.Success(step)
        }

        private fun parseBounds(
            spec: String,
            hasStep: Boolean,
            minimum: Int,
            maximum: Int,
        ): Result<Pair<Int, Int>, String> {
            if (spec == "*") return Result.Success(minimum to maximum)
            return parseNumericBounds(spec.split('-'), hasStep, maximum)
        }

        private fun parseNumericBounds(
            range: List<String>,
            hasStep: Boolean,
            maximum: Int,
        ): Result<Pair<Int, Int>, String> {
            if (range.size > 2) return Result.Failure("Invalid cron range.")
            val start = range[0].toIntOrNull() ?: return Result.Failure("Cron fields must be numeric.")
            val end = parseRangeEnd(range, start, hasStep, maximum).getOrElse { return Result.Failure(it) }
            return Result.Success(start to end)
        }

        private fun parseRangeEnd(
            range: List<String>,
            start: Int,
            hasStep: Boolean,
            maximum: Int,
        ): Result<Int, String> {
            if (range.size == 2) {
                val parsed = range[1].toIntOrNull() ?: return Result.Failure("Invalid cron range.")
                return Result.Success(parsed)
            }
            return Result.Success(if (hasStep) maximum else start)
        }

        private fun buildProgression(
            start: Int,
            end: Int,
            step: Int,
            minimum: Int,
            maximum: Int,
        ): Result<IntProgression, String> {
            if (!inBounds(start, minimum, maximum) || !inBounds(end, start, maximum)) {
                return Result.Failure("Cron field is out of range.")
            }
            return Result.Success(start..end step step)
        }

        private fun inBounds(value: Int, low: Int, high: Int): Boolean = value >= low && value <= high
    }
}
