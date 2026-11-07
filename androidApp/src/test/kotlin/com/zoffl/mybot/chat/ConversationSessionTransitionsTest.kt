package com.zoffl.mybot.chat

import android.app.Application
import com.zoffl.mybot.gateway.runtime.AgentConnection
import com.zoffl.mybot.gateway.runtime.AgentRuntimeReservations
import com.zoffl.mybot.gateway.runtime.SessionCommand
import com.zoffl.mybot.gateway.runtime.SessionEvent
import com.zoffl.mybot.gateway.runtime.SessionResponseData
import com.zoffl.mybot.stateful.chat.ChatControl
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ConversationEventReader
import com.zoffl.mybot.stateful.chat.ConversationSession
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.stateful.device.DeviceControlState
import com.zoffl.mybot.stateful.device.DeviceState
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.appJson
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ConversationSessionTransitionsTest {
    @Test fun directCommandsPreserveRapidCommandOrder() = runTest {
        val transport = Transport(testScheduler)
        try {
            runCurrent()
            transport.ready()
            runCurrent()
            assertTrue(transport.session.send("Run a command"))
            val stopping = async(start = CoroutineStart.UNDISPATCHED) { transport.session.control(ChatControl.Stop) }
            assertEquals(listOf("get_state", "get_messages"), transport.commands().map { it.type })
            verify(exactly = 1) { transport.device.resume("owner", any()) }
            runCurrent()
            assertEquals(listOf("get_state", "get_messages", "prompt", "abort"), transport.commands().map { it.type })
            verify(exactly = 1) { transport.device.resume("owner", any()) }
            transport.session.close()
            runCurrent()
            assertFalse(stopping.await())
            verify(exactly = 1) { transport.device.unregister("owner") }
        } finally { transport.session.close(); runCurrent() }
    }

    @Test fun stopWaitsForDeviceCleanupAndCloseDefeatsItsLateCompletion() = runTest {
        val transport = Transport(testScheduler)
        try {
            runCurrent()
            transport.ready()
            runCurrent()
            assertTrue(transport.session.send("Run a command"))
            val stopping = async(start = CoroutineStart.UNDISPATCHED) { transport.session.control(ChatControl.Stop) }
            runCurrent()
            val request = transport.commands().last()
            transport.events.send(SessionEvent(id = request.id, type = "response", command = "abort", success = true, data = transport.idle))
            runCurrent()
            assertFalse(stopping.isCompleted)
            assertEquals(ChatPhase.Responding, transport.session.state.value.chat.phase)
            assertFalse(transport.session.send("Wait for cleanup"))
            transport.session.close()
            runCurrent()
            assertFalse(stopping.await())
            val closed = transport.session.state.value
            transport.cleanup.complete()
            runCurrent()
            assertEquals(closed, transport.session.state.value)
            verify(exactly = 1) { transport.device.finish("owner") }
            verify(exactly = 1) { transport.device.unregister("owner") }
        } finally {
            transport.cleanup.complete()
            transport.session.close()
        }
    }

    @Test fun bufferedNativeRepliesCannotReplaceTheFirstFailure() = runTest {
        val transport = Transport(testScheduler)
        try {
            runCurrent()
            transport.ready()
            runCurrent()
            transport.events.send(SessionEvent(type = "fatal", error = "Original failure"))
            transport.events.send(SessionEvent(type = "snapshot", data = transport.idle))
            runCurrent()
            assertEquals(ChatPhase.Failed, transport.session.state.value.chat.phase)
            assertEquals("Original failure", transport.session.state.value.chat.error)
            assertFalse(transport.session.send("Rejected after failure"))
            verify(exactly = 1) { transport.device.unregister("owner") }
        } finally {
            transport.cleanup.complete()
            transport.session.close()
        }
    }

    private class Transport(scheduler: TestCoroutineScheduler) {
        val events = Channel<SessionEvent>(Channel.UNLIMITED)
        val cleanup = Job()
        val idle = SessionResponseData(thinkingLevel = "off", activity = "idle", activityMessage = "")
        private val sent = ByteArrayOutputStream()
        private val deviceState = MutableStateFlow<DeviceState>(Readiness.Ready(DeviceControlState()))
        private val released = Job().apply { complete() }
        val device = mockk<AndroidDeviceControl> {
            every { state } returns deviceState
            every { register(any()) } returns "owner"
            every { resume(any(), any()) } just Runs
            every { finish(any()) } returns cleanup
            every { unregister(any()) } returns released
        }
        private val reader = mockk<ConversationEventReader> {
            coEvery { this@mockk.invoke(any<InputStream>(), any<suspend (String) -> Boolean>()) } coAnswers {
                val receive = arg<suspend (String) -> Boolean>(1)
                for (event in events) if (!receive(appJson.encodeToString(event))) return@coAnswers false
                true
            }
        }
        private val open = mockk<suspend (String) -> Result<AgentConnection, String>> {
            coEvery { this@mockk.invoke(any()) } answers {
                Result.Success(AgentConnection(ByteArrayInputStream(byteArrayOf()), sent, null) { events.close() })
            }
        }
        val session = ConversationSession(deviceControl = device, reservations = AgentRuntimeReservations(),
            ioDispatcher = StandardTestDispatcher(scheduler), readEvents = reader, openConnection = open)

        fun commands() = sent.toString(Charsets.UTF_8).lineSequence().filter { it.isNotBlank() }
            .map { appJson.decodeFromString<SessionCommand>(it) }.toList()

        suspend fun ready() {
            val command = commands().single { it.type == "get_messages" }
            events.send(SessionEvent(id = command.id, type = "response", command = command.type, success = true, data = idle))
        }
    }
}
