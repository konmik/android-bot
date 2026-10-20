package com.zoffl.mybot.chat

import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.TestTimeSource
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

@RunWith(Parameterized::class)
class RetryCountdownTest(private val waitMillis: Long, private val elapsedNanos: Long, private val expectedSeconds: Long) {
    @Test
    fun showsTheRoundedUpTimeUntilTheRetryDeadline() {
        val time = TestTimeSource()
        val retry = PiActivity.Retrying(1, 3, waitMillis, time.markNow())

        time += elapsedNanos.nanoseconds

        assertEquals(expectedSeconds, retry.remainingSeconds)
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "wait={0}ms, elapsed={1}ns, remaining={2}s")
        fun examples(): List<Array<Any>> = listOf(
            arrayOf(1500L, 0L, 2L),
            arrayOf(1500L, 499_000_000L, 2L),
            arrayOf(1500L, 500_000_000L, 1L),
            arrayOf(1500L, 999_000_000L, 1L),
            arrayOf(1500L, 1_000_000_000L, 1L),
            arrayOf(1500L, 1_499_999_999L, 1L),
            arrayOf(1500L, 1_500_000_000L, 0L),
            arrayOf(1500L, 10_000_000_000L, 0L),
            arrayOf(0L, 0L, 0L),
            arrayOf(1L, 0L, 1L),
            arrayOf(1L, 1_000_000L, 0L),
            arrayOf(1000L, 0L, 1L),
        )
    }
}
