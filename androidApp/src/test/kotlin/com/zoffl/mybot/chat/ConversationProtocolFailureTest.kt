package com.zoffl.mybot.chat

import android.app.Application
import com.zoffl.mybot.DeviceTestOwners
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.assertFailure
import com.zoffl.mybot.util.assertSuccess
import com.zoffl.mybot.gateway.runtime.AgentConnection
import com.zoffl.mybot.gateway.runtime.AgentRuntimeReservations
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ConversationSession
import com.zoffl.mybot.stateful.chat.readConversationEvents

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
class ConversationProtocolFailureTest {
    @Test
    fun stoppingTheEventConsumerLeavesLaterFramesUndeliveredAndClosesTheInput() = runTest {
        var closed = false
        val input = object : ByteArrayInputStream("first\nsecond\n".toByteArray()) {
            override fun close() { closed = true; super.close() }
        }
        val received = mutableListOf<String>()
        assertFalse(readConversationEvents(input) { received.add(it); false })
        assertEquals(listOf("first"), received)
        assertTrue(closed)
    }

    @Test
    fun rejectedStartupPublishesTheAgentErrorAndRejectsFurtherWork() = runTest {
        val fixture = Transport(StandardTestDispatcher(testScheduler))
        val error = "Runtime worker operation failed. Workspace is unavailable"
        val input = "{\"type\":\"fatal\",\"error\":\"$error\"}\n".byteInputStream()
        val session = fixture.session(input)
        try {
            runCurrent()
            val failed = session.state.value
            assertEquals(ChatPhase.Failed, failed.phase)
            assertEquals(error, failed.error)
            assertFalse(session.send("Do not send this after startup failed"))
            session.loadOlder()
            assertEquals(failed, session.state.value)
            fixture.assertReleased()
            assertEquals(1, fixture.closures)
        } finally { session.close() }
    }

    @Test
    fun startupWriteFailureKeepsItsErrorWhenTransportCleanupAlsoFails() = runTest {
        val fixture = Transport(StandardTestDispatcher(testScheduler))
        val output = object : OutputStream() {
            override fun write(value: Int) { throw IOException("Pipe is closed") }
        }
        val session = fixture.session(output = output, failClosing = true)
        try {
            runCurrent()
            assertEquals(ChatPhase.Failed, session.state.value.phase)
            assertEquals("Pipe is closed", session.state.value.error)
            assertEquals(1, fixture.closures)
            fixture.assertReleased()
            session.close()
            session.close()
            session.awaitClosed("startup-write").assertSuccess()
            assertEquals(1, fixture.closures)
        } finally { session.close() }
    }

    @Test
    fun sessionOutputFailurePublishesTheReadError() = runTest {
        for (message in listOf("Protocol read failed", null)) {
            val fixture = Transport(StandardTestDispatcher(testScheduler))
            val input = object : InputStream() {
                override fun read(): Int { throw IOException(message) }
            }
            val session = fixture.session(input)
            try {
                runCurrent()
                assertEquals(ChatPhase.Failed, session.state.value.phase)
                assertEquals(message ?: "Could not read from the session.", session.state.value.error)
                fixture.assertReleased()
                assertEquals(1, fixture.closures)
            } finally { session.close() }
        }
    }

    @Test
    fun diagnosticReadFailureIsNotReplacedByTheFollowingEndOfOutput() = runTest {
        val fixture = Transport(StandardTestDispatcher(testScheduler))
        val errors = object : InputStream() {
            override fun read(): Int { throw IOException("Diagnostic pipe failed") }
        }
        val session = fixture.session(errors = errors)
        try {
            runCurrent()
            assertEquals(ChatPhase.Failed, session.state.value.phase)
            assertEquals("Diagnostic pipe failed", session.state.value.error)
            fixture.assertReleased()
        } finally { session.close() }
    }

    @Test
    fun stoppedSessionReportsOnlyTheNewestDiagnosticTail() = runTest {
        val fixture = Transport(StandardTestDispatcher(testScheduler))
        val diagnostics = "Earlier output must be discarded\n" + "x".repeat(5_000) + "\nFinal diagnostic\n"
        val session = fixture.session(errors = diagnostics.byteInputStream())
        try {
            runCurrent()
            val message = checkNotNull(session.state.value.error)
            assertEquals(ChatPhase.Failed, session.state.value.phase)
            assertTrue(message.startsWith("The session stopped. "))
            assertTrue(message.endsWith("Final diagnostic"))
            assertFalse(message.contains("Earlier output must be discarded"))
            assertTrue(message.length <= "The session stopped. ".length + 4_096)
            fixture.assertReleased()
        } finally { session.close() }
    }

    @Test
    fun closingDuringDiagnosticReadDoesNotPublishAnError() = runTest {
        val fixture = Transport(StandardTestDispatcher(testScheduler))
        lateinit var session: ConversationSession
        val errors = object : InputStream() {
            override fun read(): Int {
                session.close()
                throw IOException("Read interrupted by close")
            }
        }
        session = fixture.session(errors = errors)
        runCurrent()
        assertNull(session.state.value.error)
        assertFalse(session.send("Rejected after close"))
        fixture.assertReleased()
        session.awaitClosed("closed-diagnostic").assertSuccess()
        assertEquals(1, fixture.closures)
    }

    @Test
    fun aConnectionAcquiredAfterCloseIsReleasedWithoutReadingOrWriting() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val deviceControl = DeviceTestOwners(dispatcher).deviceControl
        val released = CompletableDeferred<Unit>()
        var owner = ""
        var reads = 0
        var writes = 0
        var closures = 0
        val session = ConversationSession(deviceControl = deviceControl,
            reservations = AgentRuntimeReservations(), ioDispatcher = dispatcher) { registered ->
            owner = registered
            released.await()
            Result.Success(AgentConnection(object : InputStream() {
                override fun read(): Int { reads++; return -1 }
            }, object : OutputStream() {
                override fun write(value: Int) { writes++ }
            }, null) { closures++ })
        }
        try {
            runCurrent()
            assertTrue(owner.isNotEmpty())
            session.close()
            runCurrent()
            assertEquals("invalid_owner", deviceControl.displayPolicy(owner).assertFailure().code)
            released.complete(Unit)
            runCurrent()
            session.awaitClosed("late-connection").assertSuccess()
            assertEquals(1, closures)
            assertEquals(0, reads)
            assertEquals(0, writes)
            assertFalse(session.send("Rejected after close"))
        } finally {
            released.complete(Unit)
            session.close()
        }
    }

    private class Transport(private val dispatcher: CoroutineDispatcher) {
        private val deviceControl = DeviceTestOwners(dispatcher).deviceControl
        private var owner = ""
        var closures = 0
            private set

        fun session(
            input: InputStream = ByteArrayInputStream(byteArrayOf()),
            output: OutputStream = ByteArrayOutputStream(),
            errors: InputStream? = null,
            failClosing: Boolean = false,
        ) = ConversationSession(deviceControl = deviceControl, reservations = AgentRuntimeReservations(),
            ioDispatcher = dispatcher) { registered ->
            owner = registered
            Result.Success(AgentConnection(input, output, errors) {
                closures++
                if (failClosing) throw IOException("Cleanup failed")
            })
        }

        fun assertReleased() {
            assertEquals("invalid_owner", deviceControl.displayPolicy(owner).assertFailure().code)
        }
    }
}
