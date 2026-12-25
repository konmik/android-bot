package com.zoffl.android.bot.schedule

import io.mockk.*
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.result.assertFailure
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.ExperimentalCoroutinesApi
import com.zoffl.android.bot.gateway.runtime.readCommandTail
import kotlinx.coroutines.test.StandardTestDispatcher

@OptIn(ExperimentalCoroutinesApi::class)
class ShellOutputTest {
    @Test fun outputKeepsOnlyItsBoundedTail() = runTest {
        val output = "discarded".repeat(3000) + "kept"
        assertEquals(output.takeLast(16384), readCommandTail(output.reader(), 16384, StandardTestDispatcher(testScheduler)).assertSuccess())
    }

    @Test fun anActiveReadFailureIsPreserved() = runTest {
        val expected = IOException("Read failed")
        val input = mockk<InputStream> {
            every { read(any<ByteArray>(), any(), any()) } throws expected
            every { close() } just Runs
        }
        assertEquals(expected.message, readCommandTail(input.reader(), 16384, StandardTestDispatcher(testScheduler)).assertFailure())
    }

    @Test fun pipeClosureCannotReplaceCancellationWithAReadFailure() = runTest {
        var closed = false
        val input = mockk<InputStream> {
            every { read(any<ByteArray>(), any(), any()) } answers {
                testScheduler.advanceTimeBy(10)
                testScheduler.runCurrent()
                check(closed)
                throw IOException("read interrupted by close() on another thread")
            }
            every { close() } answers { closed = true }
        }
        val failure = runCatching {
            withTimeout(10) {
                coroutineScope {
                    async { readCommandTail(input.reader(), 16384, StandardTestDispatcher(testScheduler)).assertSuccess() }
                    try { awaitCancellation() } finally { input.close() }
                }
            }
        }.exceptionOrNull()
        assertTrue(failure.toString(), failure is TimeoutCancellationException)
    }
}
