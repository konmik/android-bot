package com.zoffl.mybot.chat

import kotlinx.serialization.json.jsonObject

import kotlinx.serialization.json.JsonObject

import kotlinx.coroutines.flow.flow

import com.zoffl.mybot.util.appJson

import com.zoffl.mybot.util.captureResult

import com.zoffl.mybot.fixtures.conversationSession

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import android.app.Application
import com.zoffl.mybot.DeviceTestOwners
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.assertFailure
import com.zoffl.mybot.util.assertSuccess
import com.zoffl.mybot.gateway.runtime.AgentWorkerId
import com.zoffl.mybot.gateway.runtime.AgentHostGateway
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

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
class ConversationProtocolFailureTest {
    @Test
    fun rejectedStartupPublishesTheAgentErrorAndRejectsFurtherWork() = runTest {
        val fixture = Transport(StandardTestDispatcher(testScheduler))
        val error = "Runtime worker operation failed. Workspace is unavailable"
        val input = "{\"type\":\"fatal\",\"error\":\"$error\"}\n".byteInputStream()
        val session = fixture.session(input)
        try {
            runCurrent()
            val failed = session.state.value.chat
            assertEquals(ChatPhase.Failed, failed.phase)
            assertEquals(error, failed.error)
            assertFalse(session.send("Do not send this after startup failed"))
            session.loadOlder()
            assertEquals(failed, session.state.value.chat)
            fixture.assertReleased()
            assertEquals(1, fixture.closures)
        } finally { session.close() }
    }

    @Test
    fun startupWriteFailureKeepsItsErrorWhenTransportCleanupAlsoFails() = runTest {
        val fixture = Transport(StandardTestDispatcher(testScheduler))
        val output = mockk<OutputStream> {
                every { write(any<Int>()) } answers {
                    val value = firstArg<Int>()
                    throw IOException("Pipe is closed")
                }
                every { write(any<ByteArray>()) } answers { firstArg<ByteArray>().forEach { (self as OutputStream).write(it.toInt()) } }
                every { write(any<ByteArray>(), any(), any()) } answers {
                    val bytes = firstArg<ByteArray>()
                    val offset = secondArg<Int>()
                    repeat(thirdArg<Int>()) { (self as OutputStream).write(bytes[offset + it].toInt()) }
                }
                every { flush() } returns Unit
                every { close() } answers { Unit }
            }
        val session = fixture.session(output = output, failClosing = true)
        try {
            runCurrent()
            assertEquals(ChatPhase.Failed, session.state.value.chat.phase)
            assertEquals("Pipe is closed", session.state.value.chat.error)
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
            val input = mockk<InputStream> {
                every { read() } answers { throw IOException(message) }
                every { read(any<ByteArray>()) } answers { throw IOException(message) }
                every { read(any<ByteArray>(), any(), any()) } answers { throw IOException(message) }
                every { close() } answers { Unit }
            }
            val session = fixture.session(input)
            try {
                runCurrent()
                assertEquals(ChatPhase.Failed, session.state.value.chat.phase)
                assertEquals(message ?: "Could not read from the session.", session.state.value.chat.error)
                fixture.assertReleased()
                assertEquals(1, fixture.closures)
            } finally { session.close() }
        }
    }

    @Test
    fun diagnosticReadFailureIsNotReplacedByTheFollowingEndOfOutput() = runTest {
        val fixture = Transport(StandardTestDispatcher(testScheduler))
        val errors = mockk<InputStream> {
                every { read() } answers { throw IOException("Diagnostic pipe failed") }
                every { read(any<ByteArray>()) } answers { throw IOException("Diagnostic pipe failed") }
                every { read(any<ByteArray>(), any(), any()) } answers { throw IOException("Diagnostic pipe failed") }
                every { close() } answers { Unit }
            }
        val session = fixture.session(errors = errors)
        try {
            runCurrent()
            assertEquals(ChatPhase.Failed, session.state.value.chat.phase)
            assertEquals("Diagnostic pipe failed", session.state.value.chat.error)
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
            val message = checkNotNull(session.state.value.chat.error)
            assertEquals(ChatPhase.Failed, session.state.value.chat.phase)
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
        val errors = mockk<InputStream> {
                every { read() } answers { session.close()
                throw IOException("Read interrupted by close") }
                every { read(any<ByteArray>()) } answers { session.close()
                throw IOException("Read interrupted by close") }
                every { read(any<ByteArray>(), any(), any()) } answers { session.close()
                throw IOException("Read interrupted by close") }
                every { close() } answers { Unit }
            }
        session = fixture.session(errors = errors)
        runCurrent()
        assertNull(session.state.value.chat.error)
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
        val session = conversationSession(deviceControl = deviceControl,
            ioDispatcher = dispatcher,
            host = mockk<AgentHostGateway> {
            coEvery { open(any(), any(), any(), any(), any()) } coAnswers {
val registered = arg<String>(2)
owner = registered
            released.await()
            Result.Success(run {
                val commandOutput = mockk<OutputStream> {
                every { write(any<Int>()) } answers {
                    val value = firstArg<Int>()
                    writes++
                }
                every { write(any<ByteArray>()) } answers { firstArg<ByteArray>().forEach { (self as OutputStream).write(it.toInt()) } }
                every { write(any<ByteArray>(), any(), any()) } answers {
                    val bytes = firstArg<ByteArray>()
                    val offset = secondArg<Int>()
                    repeat(thirdArg<Int>()) { (self as OutputStream).write(bytes[offset + it].toInt()) }
                }
                every { flush() } returns Unit
                every { close() } answers { Unit }
            }
                var resourceClosed = false
                every { events(any()) } returns flow { val source = mockk<InputStream> {
                every { read() } answers { reads++; -1 }
                every { read(any<ByteArray>()) } answers { reads++; -1 }
                every { read(any<ByteArray>(), any(), any()) } answers { reads++; -1 }
                every { close() } answers { Unit }
            }; source.bufferedReader().use { lines -> for (line in lines.lineSequence()) if (line.isNotBlank()) emit(appJson.parseToJsonElement(line).jsonObject) } }
                every { send(any(), any()) } answers {
                    val command = secondArg<JsonObject>()
                    captureResult({ it.message ?: "Could not write to the session." }) {
                        commandOutput.write((command.toString() + "\n").toByteArray())
                        commandOutput.flush()
                    }
                }
                every { close(any()) } answers {
                    if (!resourceClosed) {
                        resourceClosed = true
                        captureResult("Could not close the session.") {  closures++  }
                    }
                    Unit
                }
                coEvery { awaitClosed(any()) } returns Result.Success(Unit)
                AgentWorkerId("worker")
            })

            }
        })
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
        ) = conversationSession(deviceControl = deviceControl,
            ioDispatcher = dispatcher,
            host = mockk<AgentHostGateway> {
            coEvery { open(any(), any(), any(), any(), any()) } coAnswers {
val registered = arg<String>(2)
owner = registered
            Result.Success(run {
                val commandOutput = output
                var resourceClosed = false
                every { events(any()) } returns flow { val source = input; source.bufferedReader().use { lines -> for (line in lines.lineSequence()) if (line.isNotBlank()) emit(appJson.parseToJsonElement(line).jsonObject) } }
                every { send(any(), any()) } answers {
                    val command = secondArg<JsonObject>()
                    captureResult({ it.message ?: "Could not write to the session." }) {
                        commandOutput.write((command.toString() + "\n").toByteArray())
                        commandOutput.flush()
                    }
                }
                every { close(any()) } answers {
                    if (!resourceClosed) {
                        resourceClosed = true
                        captureResult("Could not close the session.") {
                closures++
                if (failClosing) throw IOException("Cleanup failed")
             }
                    }
                    Unit
                }
                coEvery { awaitClosed(any()) } returns Result.Success(Unit)
                AgentWorkerId("worker")
            })

            }
        })

        fun assertReleased() {
            assertEquals("invalid_owner", deviceControl.displayPolicy(owner).assertFailure().code)
        }
    }
}
