package com.zoffl.android.bot.schedule

import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.assertEquals
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.result.assertFailure
import org.junit.Test
import com.zoffl.android.bot.stateful.schedule.CronExpression

class CronExpressionTest {
    private fun next(expression: String, after: String, zone: String = "UTC") = CronExpression.create(expression).assertSuccess().next(Instant.parse(after), ZoneId.of(zone)).assertSuccess().toString()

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
        CronExpression.create("0 0 31 2 *").assertSuccess().next(Instant.parse("2026-10-19T00:00:00Z"), ZoneId.of("UTC")).assertFailure()
        for (expression in listOf("* * * *", "60 * * * *", "*/0 * * * *", "* * * * MON", "* * * * 8", "1-0 * * * *")) {
            CronExpression.create(expression).assertFailure()
        }
    }

    @Test
    fun skipsMissingSpringMinutesAndVisitsBothAutumnMinutes() {
        assertEquals("2026-03-30T00:30:00Z", next("30 2 * * *", "2026-03-29T00:00:00Z", "Europe/Berlin"))
        assertEquals("2026-10-25T00:30:00Z", next("30 2 * * *", "2026-10-24T22:00:00Z", "Europe/Berlin"))
        assertEquals("2026-10-25T01:30:00Z", next("30 2 * * *", "2026-10-25T00:30:00Z", "Europe/Berlin"))
    }
}
