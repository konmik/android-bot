package com.zoffl.android.bot

import android.app.Application
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.runtime.AndroidProcessGroups
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkStatic
import io.mockk.unmockkConstructor
import io.mockk.unmockkStatic
import io.mockk.verify
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
class AndroidProcessGroupsCoverageTest {
    @Test
    fun androidProcessGroupsOpenFailuresAndCancellation() = runTest {
        withProcessMocks {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val groups = AndroidProcessGroups(mockDispatchers(dispatcher))
            every { anyConstructed<ProcessBuilder>().environment() } returns mutableMapOf()

            every { anyConstructed<ProcessBuilder>().start() } throws IOException("spawn boom")
            assertEquals("spawn boom", groups.open(listOf("cmd"), emptyMap(), true).assertFailure())

            every { anyConstructed<ProcessBuilder>().start() } throws IOException()
            assertEquals("Could not start the Linux process.", groups.open(listOf("cmd"), emptyMap(), true).assertFailure())

            val deadEmpty = mockProcess(output = "".byteInputStream(), alive = { false })
            every { anyConstructed<ProcessBuilder>().start() } returns deadEmpty
            assertEquals(
                "The Linux process did not establish its process group.",
                groups.open(listOf("cmd"), emptyMap(), false).assertFailure(),
            )
            verify(exactly = 0) { deadEmpty.destroy() }

            val deadNonNumeric = mockProcess(output = "abc\n".byteInputStream(), alive = { false })
            every { anyConstructed<ProcessBuilder>().start() } returns deadNonNumeric
            assertEquals(
                "The Linux process did not establish its process group.",
                groups.open(listOf("cmd"), emptyMap(), false).assertFailure(),
            )

            val claimErrorStream = failingInputStream(IOException("claim read error"))
            val claimErrorProcess = mockProcess(output = claimErrorStream, alive = { false })
            every { anyConstructed<ProcessBuilder>().start() } returns claimErrorProcess
            assertEquals("claim read error", groups.open(listOf("cmd"), emptyMap(), false).assertFailure())

            val nullMsgPipe = mockk<OutputStream> {
                every { write(any<ByteArray>()) } throws IOException()
                every { flush() } just Runs
                every { close() } just Runs
            }
            var alive = true
            val combinedFailProcess = mockProcess(
                output = "42\n".byteInputStream(),
                input = nullMsgPipe,
                alive = { alive },
                onDestroy = { alive = false },
                onDestroyForcibly = { alive = false },
            )
            every { anyConstructed<ProcessBuilder>().start() } returns combinedFailProcess
            every { Os.kill(-42, OsConstants.SIGTERM) } throws ErrnoException("kill", OsConstants.EACCES)
            every { Os.kill(-42, 0) } answers { if (!alive) throw ErrnoException("kill", OsConstants.ESRCH) }
            every { Os.kill(-42, OsConstants.SIGKILL) } answers { alive = false }
            val combinedError = groups.open(listOf("cmd"), emptyMap(), true).assertFailure()
            assertTrue(combinedError.startsWith("Could not write to the Linux process. "))

            every { anyConstructed<ProcessBuilder>().start() } throws CancellationException("cancel before start")
            val preStartCancel = catchCancellation { groups.open(listOf("cmd"), emptyMap(), true) }
            assertEquals("cancel before start", preStartCancel.message)
            assertTrue(preStartCancel.suppressed.isEmpty())

            val cancelPipe = mockk<OutputStream> {
                every { write(any<ByteArray>()) } throws CancellationException("cancel on start")
                every { flush() } just Runs
                every { close() } just Runs
            }
            alive = true
            val cancelSuccessProcess = mockProcess(
                output = "42\n".byteInputStream(),
                input = cancelPipe,
                alive = { alive },
                onDestroy = { alive = false },
                onDestroyForcibly = { alive = false },
            )
            every { anyConstructed<ProcessBuilder>().start() } returns cancelSuccessProcess
            every { Os.kill(-42, OsConstants.SIGTERM) } answers { alive = false }
            val cleanCancel = catchCancellation { groups.open(listOf("cmd"), emptyMap(), true) }
            assertEquals("cancel on start", cleanCancel.message)
            assertTrue(cleanCancel.suppressed.isEmpty())

            alive = true
            val cancelFailProcess = mockProcess(
                output = "42\n".byteInputStream(),
                input = cancelPipe,
                alive = { alive },
                onDestroy = { alive = false },
                onDestroyForcibly = { alive = false },
            )
            every { anyConstructed<ProcessBuilder>().start() } returns cancelFailProcess
            every { Os.kill(-42, OsConstants.SIGTERM) } throws ErrnoException("kill", OsConstants.EACCES)
            val failedReleaseCancel = catchCancellation { groups.open(listOf("cmd"), emptyMap(), true) }
            assertEquals("cancel on start", failedReleaseCancel.message)
            assertEquals(1, failedReleaseCancel.suppressed.size)
        }
    }

    @Test
    fun androidProcessGroupsStreamAndCollectFailures() = runTest {
        withProcessMocks {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val groups = AndroidProcessGroups(mockDispatchers(dispatcher))
            every { anyConstructed<ProcessBuilder>().environment() } returns mutableMapOf()

            var outRead = 0
            val failingOut = mockk<InputStream> {
                every { available() } returns 0
                every { read(any<ByteArray>(), any(), any()) } answers {
                    outRead += 1
                    when (outRead) {
                        1 -> copyBytes("42\n", firstArg(), secondArg())
                        2 -> throw IOException("out err")
                        else -> throw IOException()
                    }
                }
                every { close() } just Runs
            }
            var diagRead = 0
            val failingDiag = mockk<InputStream> {
                every { available() } returns 0
                every { read(any<ByteArray>(), any(), any()) } answers {
                    diagRead += 1
                    if (diagRead == 1) throw IOException("diag err") else throw IOException()
                }
                every { close() } just Runs
            }
            var waitCalls = 0
            var alive = true
            val streamFailProcess = mockProcess(
                output = failingOut,
                diagnostics = failingDiag,
                alive = { alive },
                waitFor = {
                    waitCalls += 1
                    if (waitCalls == 1) throw InterruptedException("wait err") else throw InterruptedException()
                },
            )
            every { anyConstructed<ProcessBuilder>().start() } returns streamFailProcess
            every { Os.kill(-42, OsConstants.SIGTERM) } answers { alive = false }
            every { Os.kill(-42, 0) } answers { if (!alive) throw ErrnoException("kill", OsConstants.ESRCH) }

            val streamId = groups.open(listOf("cmd"), emptyMap(), false).assertSuccess()
            assertEquals("out err", groups.nextLine(streamId).assertFailure())
            assertEquals("Could not read Linux output.", groups.nextLine(streamId).assertFailure())
            assertEquals("diag err", groups.nextDiagnostic(streamId).assertFailure())
            assertEquals("Could not read Linux diagnostics.", groups.nextDiagnostic(streamId).assertFailure())
            assertEquals("wait err", groups.awaitExit(streamId).assertFailure())
            assertEquals("Could not await the Linux process.", groups.awaitExit(streamId).assertFailure())
            assertEquals(Unit, groups.release(streamId).assertSuccess())

            var stdoutStage = 0
            val stdoutCollectFail = mockk<InputStream> {
                every { available() } returns 0
                every { read(any<ByteArray>(), any(), any()) } answers {
                    stdoutStage += 1
                    if (stdoutStage == 1) copyBytes("42\n", firstArg(), secondArg()) else throw IOException("stdout boom")
                }
                every { close() } just Runs
            }
            alive = true
            every { anyConstructed<ProcessBuilder>().start() } returns mockProcess(
                output = stdoutCollectFail,
                diagnostics = "ok".byteInputStream(),
                alive = { alive },
            )
            val id1 = groups.open(listOf("cmd"), emptyMap(), false).assertSuccess()
            assertEquals("stdout boom", groups.collect(id1, 100).assertFailure())
            assertEquals(Unit, groups.release(id1).assertSuccess())

            alive = true
            every { anyConstructed<ProcessBuilder>().start() } returns mockProcess(
                output = "42\nok".byteInputStream(),
                diagnostics = failingInputStream(IOException("stderr boom")),
                alive = { alive },
            )
            val id2 = groups.open(listOf("cmd"), emptyMap(), false).assertSuccess()
            assertEquals("stderr boom", groups.collect(id2, 100).assertFailure())
            assertEquals(Unit, groups.release(id2).assertSuccess())

            alive = true
            every { anyConstructed<ProcessBuilder>().start() } returns mockProcess(
                output = "42\nok".byteInputStream(),
                diagnostics = "err".byteInputStream(),
                alive = { alive },
                waitFor = { throw InterruptedException("exit boom") },
            )
            val id3 = groups.open(listOf("cmd"), emptyMap(), false).assertSuccess()
            assertEquals("exit boom", groups.collect(id3, 100).assertFailure())
            assertEquals(Unit, groups.release(id3).assertSuccess())
        }
    }

    @Test
    fun androidProcessGroupsReleaseConcurrencyErrorsAndStreamCloseFailures() = runTest {
        withProcessMocks {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val groups = AndroidProcessGroups(mockDispatchers(dispatcher))
            every { anyConstructed<ProcessBuilder>().environment() } returns mutableMapOf()

            var alive = true
            var probeCount = 0
            every { anyConstructed<ProcessBuilder>().start() } returns mockProcess(
                output = "42\n".byteInputStream(),
                alive = { alive },
            )
            every { Os.kill(-42, OsConstants.SIGTERM) } answers { alive = false }
            every { Os.kill(-42, 0) } answers {
                probeCount += 1
                if (probeCount > 1) throw ErrnoException("kill", OsConstants.ESRCH)
            }
            val concurrentId = groups.open(listOf("cmd"), emptyMap(), false).assertSuccess()
            val releaseFirst = async { groups.release(concurrentId) }
            val releaseSecond = async { groups.release(concurrentId) }
            assertEquals(Unit, releaseFirst.await().assertSuccess())
            assertEquals(Unit, releaseSecond.await().assertSuccess())
            verify(exactly = 1) { Os.kill(-42, OsConstants.SIGTERM) }

            alive = true
            every { anyConstructed<ProcessBuilder>().start() } returns mockProcess(
                output = "42\n".byteInputStream(),
                alive = { alive },
            )
            every { Os.kill(-42, OsConstants.SIGTERM) } throws IllegalStateException("signal crash")
            every { Os.kill(-42, 0) } answers { if (!alive) throw ErrnoException("kill", OsConstants.ESRCH) }
            val crashId = groups.open(listOf("cmd"), emptyMap(), false).assertSuccess()
            assertEquals("signal crash", groups.release(crashId).assertFailure())
            every { Os.kill(-42, OsConstants.SIGTERM) } throws IllegalStateException()
            assertEquals("Could not release the Linux process.", groups.release(crashId).assertFailure())
            every { Os.kill(-42, OsConstants.SIGTERM) } answers { alive = false }
            assertEquals(Unit, groups.release(crashId).assertSuccess())

            val stubbornProcess = mockProcess(
                output = "bad\n".byteInputStream(),
                alive = { true },
                onDestroy = {},
                onDestroyForcibly = {},
            )
            every { anyConstructed<ProcessBuilder>().start() } returns stubbornProcess
            assertEquals(
                "The Linux process did not establish its process group. The Linux process group did not stop.",
                groups.open(listOf("cmd"), emptyMap(), false).assertFailure(),
            )
            verify(exactly = 1) { stubbornProcess.destroyForcibly() }

            alive = true
            var killed = false
            val ghostGroupProcess = mockProcess(
                output = "42\n".byteInputStream(),
                alive = { alive },
                onDestroy = { alive = false },
                onDestroyForcibly = { alive = false },
            )
            every { anyConstructed<ProcessBuilder>().start() } returns ghostGroupProcess
            every { Os.kill(-42, OsConstants.SIGTERM) } answers { alive = false }
            every { Os.kill(-42, OsConstants.SIGKILL) } answers { killed = true }
            every { Os.kill(-42, 0) } answers {
                if (killed) throw ErrnoException("kill", OsConstants.EPERM)
            }
            val ghostId = groups.open(listOf("cmd"), emptyMap(), false).assertSuccess()
            assertTrue(groups.release(ghostId).assertFailure().contains("kill"))
            verify(exactly = 0) { ghostGroupProcess.destroyForcibly() }

            alive = true
            val firstCloseFailOut = mockk<OutputStream> {
                every { close() } throws IOException("close first")
            }
            val secondCloseFailErr = mockk<InputStream> {
                every { close() } throws IOException("close second")
            }
            every { anyConstructed<ProcessBuilder>().start() } returns mockProcess(
                output = "42\n".byteInputStream(),
                diagnostics = secondCloseFailErr,
                input = firstCloseFailOut,
                alive = { alive },
            )
            every { Os.kill(-42, OsConstants.SIGTERM) } answers { alive = false }
            every { Os.kill(-42, 0) } answers { if (!alive) throw ErrnoException("kill", OsConstants.ESRCH) }
            val closeFailId1 = groups.open(listOf("cmd"), emptyMap(), false).assertSuccess()
            assertEquals("close first", groups.release(closeFailId1).assertFailure())

            alive = true
            val nullCloseFailOut = mockk<OutputStream> {
                every { close() } throws IOException()
            }
            every { anyConstructed<ProcessBuilder>().start() } returns mockProcess(
                output = "42\n".byteInputStream(),
                input = nullCloseFailOut,
                alive = { alive },
            )
            val closeFailId2 = groups.open(listOf("cmd"), emptyMap(), false).assertSuccess()
            assertEquals("Could not close the Linux process streams.", groups.release(closeFailId2).assertFailure())
        }
    }

    private inline fun withProcessMocks(block: () -> Unit) {
        mockkConstructor(ProcessBuilder::class)
        mockkStatic(Os::class)
        try {
            block()
        } finally {
            unmockkStatic(Os::class)
            unmockkConstructor(ProcessBuilder::class)
        }
    }

    private suspend fun catchCancellation(block: suspend () -> Unit): CancellationException {
        val caught = try {
            block()
            null
        } catch (cancelled: CancellationException) {
            cancelled
        }
        assertNotNull(caught)
        return caught!!
    }

    private fun copyBytes(text: String, buffer: ByteArray, offset: Int): Int {
        val bytes = text.toByteArray(Charsets.UTF_8)
        bytes.copyInto(buffer, offset)
        return bytes.size
    }

    private fun failingInputStream(error: IOException): InputStream = mockk {
        every { available() } returns 0
        every { read(any<ByteArray>(), any(), any()) } throws error
        every { read(any<ByteArray>()) } throws error
        every { read() } throws error
        every { close() } just Runs
    }

    private fun mockProcess(
        output: InputStream,
        diagnostics: InputStream = "".byteInputStream(),
        input: OutputStream = ByteArrayOutputStream(),
        alive: () -> Boolean,
        waitFor: () -> Int = { 0 },
        onDestroy: () -> Unit = {},
        onDestroyForcibly: () -> Unit = {},
    ): Process = mockk {
        every { outputStream } returns input
        every { inputStream } returns output
        every { errorStream } returns diagnostics
        every { isAlive } answers { alive() }
        every { this@mockk.waitFor() } answers { waitFor() }
        every { destroy() } answers { onDestroy() }
        every { destroyForcibly() } answers { onDestroyForcibly(); self as Process }
    }
}
