package com.zoffl.android.bot.device

import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.gateway.device.readBoundedLine
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.Closeable
import java.io.IOException
import java.io.Reader
import java.io.StringReader
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertFailsWith
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class BoundedLineTest {
    private val overflow = DeviceError("invalid_arguments", "Hidden request is too large.")

    @Test
    fun emptyEndOfInputIsDistinctFromAnEmptyLine() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        StringReader("\n").use { reader ->
            assertEquals("", readBoundedLine(reader, 3, overflow, dispatcher).assertSuccess())
            assertNull(readBoundedLine(reader, 3, overflow, dispatcher).assertSuccess())
        }
        StringReader("").use { reader ->
            assertNull(readBoundedLine(reader, 3, overflow, dispatcher).assertSuccess())
        }
    }

    @Test
    fun unterminatedFinalLinesAreReturnedBeforeEndOfInput() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        StringReader("one\ntwo").use { reader ->
            assertEquals("one", readBoundedLine(reader, 3, overflow, dispatcher).assertSuccess())
            assertEquals("two", readBoundedLine(reader, 3, overflow, dispatcher).assertSuccess())
            assertNull(readBoundedLine(reader, 3, overflow, dispatcher).assertSuccess())
        }
    }

    @Test
    fun carriageReturnsAreRemovedWithoutEndingTheLine() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        StringReader("\ra\rb\r\nc\rd\r").use { reader ->
            assertEquals("ab", readBoundedLine(reader, 3, overflow, dispatcher).assertSuccess())
            assertEquals("cd", readBoundedLine(reader, 3, overflow, dispatcher).assertSuccess())
            assertNull(readBoundedLine(reader, 3, overflow, dispatcher).assertSuccess())
        }
        StringReader("\r\r").use { reader ->
            assertNull(readBoundedLine(reader, 3, overflow, dispatcher).assertSuccess())
        }
    }

    @Test
    fun exactLimitAllowsNewlineOrEndOfInput() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        for (source in listOf("abc\n", "abc")) {
            StringReader(source).use { reader ->
                assertEquals("abc", readBoundedLine(reader, 3, overflow, dispatcher).assertSuccess())
                assertNull(readBoundedLine(reader, 3, overflow, dispatcher).assertSuccess())
            }
        }
    }

    @Test
    fun overflowReturnsTheCallersErrorAndLeavesTheNextLineIntact() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        StringReader("abcdef\nnext").use { reader ->
            assertSame(overflow, readBoundedLine(reader, 3, overflow, dispatcher).assertFailure())
            assertEquals("next", readBoundedLine(reader, 4, overflow, dispatcher).assertSuccess())
        }
    }

    @Test
    fun exactLimitAllowsCarriageReturnBeforeNewline() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        StringReader("abc\r\n").use { reader ->
            assertEquals("abc", readBoundedLine(reader, 3, overflow, dispatcher).assertSuccess())
            assertNull(readBoundedLine(reader, 3, overflow, dispatcher).assertSuccess())
        }
    }

    @Test
    fun nativeReaderFailuresPropagateToTheCaller() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val reader = StringReader("available before closing")
        reader.close()
        assertFailsWith<IOException> { readBoundedLine(reader, 3, overflow, dispatcher).assertSuccess() }
    }

    @Test
    fun cancellationClosesAbortTargetAndPropagatesCancellation() = runBlocking {
        val entered = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val reader = mockk<Reader>()
        val abortTarget = mockk<Closeable>()
        every { reader.read() } answers {
            entered.countDown()
            closed.await(5, TimeUnit.SECONDS)
            throw IOException("Closed")
        }
        every { abortTarget.close() } answers { closed.countDown() }

        var caught: Throwable? = null
        val job = launch(Dispatchers.Default) {
            try {
                readBoundedLine(reader, 16, overflow, Dispatchers.IO, abortTarget)
            } catch (error: Throwable) {
                caught = error
                throw error
            }
        }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        job.cancel()
        job.join()

        assertTrue(caught is CancellationException)
        verify(exactly = 1) { abortTarget.close() }
    }

    @Test
    fun cancellationDuringOverflowDrainPropagatesCancellation() = runBlocking {
        val draining = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val reader = mockk<Reader>()
        val abortTarget = mockk<Closeable>()
        var count = 0
        every { reader.read() } answers {
            count++
            if (count <= 4) {
                'a'.code
            } else {
                draining.countDown()
                closed.await(5, TimeUnit.SECONDS)
                'b'.code
            }
        }
        every { abortTarget.close() } answers { closed.countDown() }

        var caught: Throwable? = null
        val job = launch(Dispatchers.Default) {
            try {
                readBoundedLine(reader, 3, overflow, Dispatchers.IO, abortTarget)
            } catch (error: Throwable) {
                caught = error
                throw error
            }
        }
        assertTrue(draining.await(5, TimeUnit.SECONDS))
        job.cancel()
        job.join()

        assertTrue(caught is CancellationException)
        verify(exactly = 1) { abortTarget.close() }
    }
}
