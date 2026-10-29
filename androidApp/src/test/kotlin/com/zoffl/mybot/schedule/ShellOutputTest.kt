package com.zoffl.mybot.schedule

import java.io.ByteArrayInputStream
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

@OptIn(ExperimentalCoroutinesApi::class)
class ShellOutputTest {
    @Test fun outputKeepsOnlyItsBoundedTail() = runTest {
        val output = "discarded".repeat(3000) + "kept"
        assertEquals(output.takeLast(16384), readShellOutput(ByteArrayInputStream(output.toByteArray())))
    }

    @Test fun anActiveReadFailureIsPreserved() = runTest {
        val expected = IOException("Read failed")
        val input = object : InputStream() { override fun read(): Int = throw expected }
        try {
            readShellOutput(input)
            fail("The read failure must propagate.")
        } catch (actual: IOException) { assertSame(expected, actual) }
    }

    @Test fun pipeClosureCannotReplaceCancellationWithAReadFailure() = runTest {
        var closed = false
        val input = object : InputStream() {
            override fun read(): Int {
                testScheduler.advanceTimeBy(10)
                testScheduler.runCurrent()
                check(closed)
                throw IOException("read interrupted by close() on another thread")
            }
            override fun close() { closed = true }
        }
        val failure = runCatching {
            withTimeout(10) {
                coroutineScope {
                    async { readShellOutput(input) }
                    try { awaitCancellation() } finally { input.close() }
                }
            }
        }.exceptionOrNull()
        assertTrue(failure.toString(), failure is TimeoutCancellationException)
    }
}
