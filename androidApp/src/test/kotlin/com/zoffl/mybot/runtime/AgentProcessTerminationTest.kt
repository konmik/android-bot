package com.zoffl.mybot.runtime

import android.app.Application
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.zoffl.mybot.gateway.runtime.agentProcessGroup
import com.zoffl.mybot.gateway.runtime.stopAgentProcess
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.spyk
import io.mockk.unmockkStatic
import io.mockk.verify
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Paths
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class AgentProcessTerminationTest {
    @Before
    fun nativeProcessIdentity() {
        mockkStatic(Files::class)
        mockkStatic(Os::class)
        every { Files.readAllBytes(Paths.get("/proc/123456/stat")) } returns "123456 (agent) S 1 123456 123456 0".toByteArray()
        every { Os.kill(-123456, any()) } returns Unit
        every { Os.kill(-123456, 0) } throws ErrnoException("kill", OsConstants.ESRCH)
    }

    @After
    fun restoreNativeProcessIdentity() {
        unmockkStatic(Files::class)
        unmockkStatic(Os::class)
    }

    @Test
    fun aStoppedChildReleasesItsStreamsWithoutDestroyingItAgain() {
        val child = ControlledChild(alive = false)
        stopAgentProcess(child.process).assertSuccess()
        child.assertStreamsClosed()
        verify(exactly = 0) { child.process.destroy() }
        assertFalse(child.forced)
    }

    @Test
    fun aChildThatFinishesDuringShutdownDoesNotNeedForcedTermination() {
        val child = ControlledChild(finishesWhileWaiting = true)
        stopAgentProcess(child.process).assertSuccess()
        assertFalse(child.process.isAlive)
        child.assertStreamsClosed()
        assertFalse(child.forced)
    }

    @Test
    fun aChildThatIgnoresGracefulShutdownIsForciblyTerminated() {
        val child = ControlledChild()
        stopAgentProcess(child.process).assertSuccess()
        assertFalse(child.process.isAlive)
        child.assertStreamsClosed()
        assertTrue(child.forced)
    }

    @Test
    fun aRecordedGroupCanBeStoppedAfterItsLeaderDisappears() {
        val child = ControlledChild(alive = false)
        val group = agentProcessGroup(child.process).assertSuccess()
        every { Files.readAllBytes(Paths.get("/proc/123456/stat")) } throws NoSuchFileException("/proc/123456/stat")
        stopAgentProcess(child.process, group).assertSuccess()
        child.assertStreamsClosed()
        verify(exactly = 1) { Files.readAllBytes(Paths.get("/proc/123456/stat")) }
    }

    @Test
    fun aSignalFailureIsReturnedAndStillReleasesStreams() {
        val child = ControlledChild()
        every { Os.kill(-123456, OsConstants.SIGTERM) } throws ErrnoException("kill", OsConstants.EPERM)
        assertTrue(stopAgentProcess(child.process).assertFailure().isNotBlank())
        child.assertStreamsClosed()
        assertTrue(child.process.isAlive)
        verify(exactly = 0) { child.process.destroyForcibly() }
    }

    @Test
    fun aProcessWithoutAnIdentityIsRejectedBeforeAnyGroupIsSignaled() {
        val child = ControlledChild()
        every { child.process.toString() } returns "unknown process"
        assertEquals("Could not identify the agent process.", stopAgentProcess(child.process).assertFailure())
        verify(exactly = 0) { Os.kill(any(), any()) }
    }

    private class ControlledChild(private var alive: Boolean = true, private val finishesWhileWaiting: Boolean = false) {
        var forced = false
            private set
        private val input = spyk(ByteArrayInputStream(byteArrayOf()))
        private val output = spyk(ByteArrayOutputStream())
        private val errors = spyk(ByteArrayInputStream(byteArrayOf()))

        val process = mockk<Process> {
            every { isAlive() } answers { alive }
            every { inputStream } returns input
            every { outputStream } returns output
            every { errorStream } returns errors
            every { waitFor(any(), any()) } answers {
                if (finishesWhileWaiting) alive = false
                !alive
            }
            every { waitFor() } returns 0
            every { destroy() } returns Unit
            every { destroyForcibly() } answers { forced = true; alive = false; self as Process }
            every { this@mockk.toString() } returns "Process[pid=123456]"
        }

        fun assertStreamsClosed() {
            verify(exactly = 1) { input.close() }
            verify(exactly = 1) { output.close() }
            verify(exactly = 1) { errors.close() }
        }
    }
}
