package com.zoffl.mybot.schedule

import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class CronExpressionTest {
    private fun next(expression: String, after: String, zone: String = "UTC") = CronExpression(expression).next(Instant.parse(after), ZoneId.of(zone)).toString()

    @Test
    fun supportsListsRangesStepsAndSundayAlias() {
        assertEquals("2026-10-20T08:15:00Z", next("15,45 8-10/2 * * 1-5", "2026-10-19T11:00:00Z"))
        assertEquals("2026-10-25T00:00:00Z", next("0 0 * * 7", "2026-10-19T00:00:00Z"))
        assertEquals("2026-10-19T00:15:00Z", next("*/15 * * * *", "2026-10-19T00:00:01Z"))
    }

    @Test
    fun usesDayOfMonthOrWeekdayWhenBothRestricted() {
        assertEquals("2026-10-20T00:00:00Z", next("0 0 25 * 2", "2026-10-19T00:00:00Z"))
        assertEquals("2026-10-25T00:00:00Z", next("0 0 25 * 2", "2026-10-24T00:00:00Z"))
    }

    @Test
    fun handlesLeapDaysAndRejectsImpossibleDates() {
        assertEquals("2028-02-29T00:00:00Z", next("0 0 29 2 *", "2026-10-19T00:00:00Z"))
        assertThrows(IllegalArgumentException::class.java) { next("0 0 31 2 *", "2026-10-19T00:00:00Z") }
        for (expression in listOf("* * * *", "60 * * * *", "*/0 * * * *", "* * * * MON", "* * * * 8", "1-0 * * * *")) {
            assertThrows(expression, IllegalArgumentException::class.java) { CronExpression(expression) }
        }
    }

    @Test
    fun skipsMissingSpringMinutesAndVisitsBothAutumnMinutes() {
        assertEquals("2026-03-30T00:30:00Z", next("30 2 * * *", "2026-03-29T00:00:00Z", "Europe/Berlin"))
        assertEquals("2026-10-25T00:30:00Z", next("30 2 * * *", "2026-10-24T22:00:00Z", "Europe/Berlin"))
        assertEquals("2026-10-25T01:30:00Z", next("30 2 * * *", "2026-10-25T00:30:00Z", "Europe/Berlin"))
    }
}
