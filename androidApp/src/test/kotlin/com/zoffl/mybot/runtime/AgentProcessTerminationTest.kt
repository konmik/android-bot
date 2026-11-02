package com.zoffl.mybot.runtime

import io.mockk.every
import io.mockk.mockk
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import com.zoffl.mybot.gateway.runtime.stopAgentProcess

class AgentProcessTerminationTest {
    @Test
    fun aStoppedChildReleasesItsProcessResourcesWithoutWaiting() {
        val child = ControlledChild(alive = false)
        stopAgentProcess(child.process)
        assertTrue(child.resourcesClosed)
        assertFalse(child.waited)
        assertFalse(child.forced)
    }

    @Test
    fun aChildThatFinishesDuringShutdownDoesNotNeedForcedTermination() {
        val child = ControlledChild(finishesWhileWaiting = true)
        stopAgentProcess(child.process)
        assertFalse(child.process.isAlive)
        assertTrue(child.resourcesClosed)
        assertFalse(child.forced)
    }

    @Test
    fun aChildThatIgnoresGracefulShutdownIsForciblyTerminated() {
        val child = ControlledChild()
        stopAgentProcess(child.process)
        assertFalse(child.process.isAlive)
        assertTrue(child.resourcesClosed)
        assertTrue(child.forced)
    }

    private class ControlledChild(private var alive: Boolean = true, private val finishesWhileWaiting: Boolean = false) {
        var resourcesClosed = false
            private set
        var waited = false
            private set
        var forced = false
            private set

        val process = mockk<Process> {
            every { isAlive() } answers { alive }
            every { inputStream } returns ByteArrayInputStream(byteArrayOf())
            every { outputStream } returns ByteArrayOutputStream()
            every { errorStream } returns ByteArrayInputStream(byteArrayOf())
            every { waitFor(any(), any()) } answers {
                waited = true
                if (finishesWhileWaiting) alive = false
                !alive
            }
            every { destroy() } answers { resourcesClosed = true }
            every { destroyForcibly() } answers { forced = true; alive = false; self as Process }
            every { this@mockk.toString() } returns "Controlled child without a platform-specific process description"
        }
    }
}
