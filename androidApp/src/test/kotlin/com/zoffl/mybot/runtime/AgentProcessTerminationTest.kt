package com.zoffl.mybot.runtime

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import com.zoffl.mybot.gateway.runtime.stopAgentProcess

class AgentProcessTerminationTest {
    @Test
    fun aStoppedChildReleasesItsProcessResourcesWithoutWaiting() {
        val child = ControlledChild(alive = false)
        stopAgentProcess(child)
        assertTrue(child.resourcesClosed)
        assertFalse(child.waited)
        assertFalse(child.forced)
    }

    @Test
    fun aChildThatFinishesDuringShutdownDoesNotNeedForcedTermination() {
        val child = ControlledChild(finishesWhileWaiting = true)
        stopAgentProcess(child)
        assertFalse(child.isAlive)
        assertTrue(child.resourcesClosed)
        assertFalse(child.forced)
    }

    @Test
    fun aChildThatIgnoresGracefulShutdownIsForciblyTerminated() {
        val child = ControlledChild()
        stopAgentProcess(child)
        assertFalse(child.isAlive)
        assertTrue(child.resourcesClosed)
        assertTrue(child.forced)
    }

    private class ControlledChild(private var alive: Boolean = true, private val finishesWhileWaiting: Boolean = false) : Process() {
        var resourcesClosed = false
            private set
        var waited = false
            private set
        var forced = false
            private set

        override fun isAlive(): Boolean = alive
        override fun getInputStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getErrorStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun waitFor(): Int = error("Shutdown must use a bounded wait")
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            waited = true
            if (finishesWhileWaiting) alive = false
            return !alive
        }
        override fun exitValue(): Int = if (alive) error("The child is still alive") else 0
        override fun destroy() { resourcesClosed = true }
        override fun destroyForcibly(): Process { forced = true; alive = false; return this }
        override fun toString(): String = "Controlled child without a platform-specific process description"
    }
}
