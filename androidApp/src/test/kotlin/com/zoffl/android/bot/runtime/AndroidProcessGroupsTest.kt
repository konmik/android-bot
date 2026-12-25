package com.zoffl.android.bot.runtime

import com.zoffl.android.bot.fixtures.mockDispatchers
import android.app.Application
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.zoffl.android.bot.gateway.runtime.AndroidProcessGroups
import com.zoffl.android.bot.gateway.runtime.LinuxProcessId
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkStatic
import io.mockk.Runs
import io.mockk.unmockkConstructor
import io.mockk.unmockkStatic
import io.mockk.verify
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.UUID
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
class AndroidProcessGroupsTest {
    @Before
    fun interceptProcessOperations() {
        mockkConstructor(ProcessBuilder::class)
        mockkStatic(Os::class)
    }

    @After
    fun restoreProcessOperations() {
        unmockkStatic(Os::class)
        unmockkConstructor(ProcessBuilder::class)
    }

    @Test
    fun aPreparedProcessCanStartOnceAndExposeItsStreamsUntilRelease() = runTest {
        val process = Child("message\n", "diagnostic")
        val groups = AndroidProcessGroups(mockDispatchers(StandardTestDispatcher(testScheduler)))
        val id = groups.open(listOf("fixture"), mapOf("LANG" to "C"), startImmediately = false).assertSuccess()
        assertEquals("", process.input.toString(Charsets.UTF_8.name()))
        groups.start(id, closeInput = false).assertSuccess()
        groups.start(id, closeInput = false).assertFailure()
        groups.send(id, "request\n", closeInput = true).assertSuccess()
        assertEquals("run\nrequest\n", process.input.toString(Charsets.UTF_8.name()))
        assertEquals("message", groups.nextLine(id).assertSuccess())
        assertNull(groups.nextLine(id).assertSuccess())
        assertEquals("diagnostic", groups.nextDiagnostic(id).assertSuccess())
        assertNull(groups.nextDiagnostic(id).assertSuccess())
        assertEquals(0, groups.awaitExit(id).assertSuccess())

        groups.release(id).assertSuccess()
        groups.release(id).assertSuccess()
        groups.start(id, closeInput = false).assertFailure()
        groups.send(id, "stale").assertFailure()
        groups.nextLine(id).assertFailure()
        groups.nextDiagnostic(id).assertFailure()
        groups.awaitExit(id).assertFailure()
        groups.collect(id, 50).assertFailure()
        verify(exactly = 1) { Os.kill(-process.group, OsConstants.SIGTERM) }
    }

    @Test
    fun collectionKeepsTheOutputTailAndReturnsTheExitStatus() = runTest {
        val process = Child("prefix-tail", "diagnostic", exitCode = 7)
        val groups = AndroidProcessGroups(mockDispatchers(StandardTestDispatcher(testScheduler)))
        val id = groups.open(listOf("fixture"), emptyMap(), startImmediately = true).assertSuccess()
        val output = groups.collect(id, 4).assertSuccess()
        assertEquals("tail", output.output)
        assertEquals("diagnostic", output.errors)
        assertEquals(process.exitCode, output.exitCode)
        groups.release(id).assertSuccess()
    }

    @Test
    fun malformedProcessGroupIdentityDiscardsTheUnclaimedProcess() = runTest {
        val process = Child("", "", identity = "1")
        val groups = AndroidProcessGroups(mockDispatchers(StandardTestDispatcher(testScheduler)))
        groups.open(listOf("fixture"), emptyMap(), startImmediately = true).assertFailure()
        assertFalse(process.alive)
        verify(exactly = 1) { process.process.destroy() }
        verify(exactly = 0) { Os.kill(any(), any()) }
        groups.release(LinuxProcessId(UUID.randomUUID())).assertSuccess()
    }

    @Test
    fun aStartupWriteFailureStopsTheClaimedProcessGroup() = runTest {
        val process = Child("", "")
        val pipe = mockk<OutputStream> {
            every { write(any<ByteArray>()) } throws IOException("pipe closed")
            every { close() } just Runs
        }
        every { process.process.outputStream } returns pipe
        val groups = AndroidProcessGroups(mockDispatchers(StandardTestDispatcher(testScheduler)))
        groups.open(listOf("fixture"), emptyMap(), startImmediately = true).assertFailure()
        assertFalse(process.alive)
        verify(exactly = 1) { Os.kill(-process.group, OsConstants.SIGTERM) }
        verify(exactly = 1) { pipe.close() }
    }

    @Test
    fun failedReleaseKeepsTheHandleClosedToCommandsUntilCleanupCanBeRetried() = runTest {
        val process = Child("", "")
        every { Os.kill(-process.group, OsConstants.SIGTERM) } throws ErrnoException("kill", OsConstants.EACCES)
        val groups = AndroidProcessGroups(mockDispatchers(StandardTestDispatcher(testScheduler)))
        val id = groups.open(listOf("fixture"), emptyMap(), startImmediately = true).assertSuccess()
        groups.release(id).assertFailure()
        groups.send(id, "late request").assertFailure()

        every { Os.kill(-process.group, OsConstants.SIGTERM) } answers { process.alive = false }
        groups.release(id).assertSuccess()
        assertFalse(process.alive)
        groups.release(id).assertSuccess()
        verify(exactly = 2) { Os.kill(-process.group, OsConstants.SIGTERM) }
    }

    @Test
    fun releaseEscalatesWhenTheProcessGroupIgnoresTermination() = runTest {
        val process = Child("", "")
        every { Os.kill(-process.group, OsConstants.SIGTERM) } just Runs
        every { Os.kill(-process.group, OsConstants.SIGKILL) } just Runs
        val groups = AndroidProcessGroups(mockDispatchers(StandardTestDispatcher(testScheduler)))
        val id = groups.open(listOf("fixture"), emptyMap(), startImmediately = true).assertSuccess()
        groups.release(id).assertSuccess()
        assertFalse(process.alive)
        verify(exactly = 1) { Os.kill(-process.group, OsConstants.SIGKILL) }
        verify(exactly = 1) { process.process.destroyForcibly() }
    }

    private class Child(stdout: String, stderr: String, val exitCode: Int = 0, identity: String = "42") {
        val group = 42
        val input = ByteArrayOutputStream()
        var alive = true
        val process = mockk<Process> {
            val output = "$identity\n$stdout".byteInputStream()
            val diagnostics = stderr.byteInputStream()
            every { outputStream } returns input
            every { inputStream } returns output
            every { errorStream } returns diagnostics
            every { isAlive } answers { alive }
            every { waitFor() } returns exitCode
            every { destroy() } answers { alive = false }
            every { destroyForcibly() } answers { alive = false; self as Process }
        }

        init {
            val environment = mutableMapOf<String, String>()
            every { anyConstructed<ProcessBuilder>().environment() } returns environment
            every { anyConstructed<ProcessBuilder>().start() } returns process
            every { Os.kill(-group, OsConstants.SIGTERM) } answers { alive = false }
            every { Os.kill(-group, 0) } answers {
                if (!alive) throw ErrnoException("kill", OsConstants.ESRCH)
            }
        }
    }
}
