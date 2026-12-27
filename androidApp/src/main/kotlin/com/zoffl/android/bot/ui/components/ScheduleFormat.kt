package com.zoffl.android.bot.ui.components

import com.zoffl.android.bot.R
import com.zoffl.android.bot.util.UiText
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

private fun isUpcomingDay(days: Long): Boolean = days == 0L || days == 1L

private fun isWithinWeek(days: Long): Boolean = days in 2L..6L

private fun scheduledRunPattern(days: Long, sameYear: Boolean): String = when {
    isUpcomingDay(days) -> "HH:mm"
    isWithinWeek(days) -> "EEE, HH:mm"
    sameYear -> "MMM d, HH:mm"
    else -> "MMM d, yyyy, HH:mm"
}

private fun formatScheduledRunDay(days: Long, formatted: String): UiText = when (days) {
    0L -> UiText.Resource(R.string.project_details_today, listOf(formatted))
    1L -> UiText.Resource(R.string.project_details_tomorrow, listOf(formatted))
    else -> UiText.Literal(formatted)
}

fun formatScheduleInstant(
    instant: Instant,
    now: Instant,
    zone: ZoneId,
    locale: Locale,
): UiText {
    val nowDate = now.atZone(zone).toLocalDate()
    val target = instant.atZone(zone)
    val targetDate = target.toLocalDate()
    val days = ChronoUnit.DAYS.between(nowDate, targetDate)
    val pattern = scheduledRunPattern(days, targetDate.year == nowDate.year)
    val formatted = target.format(DateTimeFormatter.ofPattern(pattern, locale))
    return formatScheduledRunDay(days, formatted)
}
