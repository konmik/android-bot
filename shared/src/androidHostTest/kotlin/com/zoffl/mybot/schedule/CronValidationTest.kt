package com.zoffl.mybot.schedule

import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class CronValidationTest {
    @Test
    fun rejectsMalformedRangesStepsAndLists() {
        val expressions = listOf(
            "", "* * * * * *", "1/2/3 * * * *", "*/x * * * *", "*/61 * * * *",
            "*/-1 * * * *", "*/ * * * *", "1-2-3 * * * *", "x * * * *",
            "1-x * * * *", "1, * * * *", ",1 * * * *", "-1 * * * *",
            "0 24 * * *", "0 0 0 * *", "0 0 * 0 *", "0 0 * 13 *", "0-60 * * * *",
        )
        for (expression in expressions) {
            assertThrows(expression, IllegalArgumentException::class.java) { CronExpression(expression) }
        }
    }

    @Test
    fun acceptsWhitespaceAndAdvancesSingleValueStepsThroughFieldMaximum() {
        val after = Instant.parse("2026-10-19T08:05:00Z")
        val expected = mapOf(
            " \t5/20 8 * * *\n" to "2026-10-19T08:25:00Z",
            "5/20 8 * * *" to "2026-10-19T08:25:00Z",
            "5 8/2 * * *" to "2026-10-19T10:05:00Z",
            "5,5,25 8 * * *" to "2026-10-19T08:25:00Z",
            "0 0 20 * *" to "2026-10-20T00:00:00Z",
            "0 0 * * 0,7" to "2026-10-25T00:00:00Z",
        )
        for ((expression, timestamp) in expected) {
            assertEquals(expression, Instant.parse(timestamp), CronExpression(expression).next(after, ZoneId.of("UTC")))
        }
    }

    @Test
    fun returnsEarliestFutureTimeWhenFieldsAreNotInOrder() {
        assertEquals(
            Instant.parse("2026-10-19T08:15:00Z"),
            CronExpression("45,15 10,8 * * *").next(Instant.parse("2026-10-19T08:00:00Z"), ZoneId.of("UTC")),
        )
        assertEquals(
            Instant.parse("2026-10-20T08:15:00Z"),
            CronExpression("15 8 * * *").next(Instant.parse("2026-10-19T08:15:00Z"), ZoneId.of("UTC")),
        )
    }

    @Test
    fun wildcardDayStepsStillRespectTheRequestedWeekday() {
        val after = Instant.parse("2026-10-20T08:00:00Z")
        val zone = ZoneId.of("UTC")
        assertEquals(Instant.parse("2026-10-26T09:00:00Z"), CronExpression("0 9 */1 * 1").next(after, zone))
        assertEquals(Instant.parse("2026-11-09T09:00:00Z"), CronExpression("0 9 */2 * 1").next(after, zone))
        assertEquals(Instant.parse("2026-10-20T09:00:00Z"), CronExpression("0 9 1-31 * 1").next(after, zone))
    }

    @Test
    fun wildcardWeekdayStepsStillRespectTheRequestedDayOfMonth() {
        val after = Instant.parse("2026-10-20T08:00:00Z")
        val zone = ZoneId.of("UTC")
        assertEquals(Instant.parse("2026-10-25T09:00:00Z"), CronExpression("0 9 25 * */1").next(after, zone))
        assertEquals(Instant.parse("2026-11-26T09:00:00Z"), CronExpression("0 9 26 * */2").next(after, zone))
        assertEquals(Instant.parse("2026-10-20T09:00:00Z"), CronExpression("0 9 25 * 0-7").next(after, zone))
    }
}
