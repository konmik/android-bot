package com.zoffl.mybot.chat

import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.fixtures.conversationSession

import android.app.Application
import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import com.zoffl.mybot.gateway.runtime.AgentWorkerId
import com.zoffl.mybot.gateway.runtime.SessionCommand
import com.zoffl.mybot.gateway.runtime.SessionEvent
import com.zoffl.mybot.gateway.runtime.SessionResponseData
import com.zoffl.mybot.stateful.chat.ChatControl
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ConversationSession
import com.zoffl.mybot.stateful.chat.ConversationStatus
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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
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
import kotlinx.serialization.json.jsonObject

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
            transport.session.send("Run a command").assertSuccess()
            val stopping = async(start = CoroutineStart.UNDISPATCHED) { transport.session.control(ChatControl.Stop) }
            verify(exactly = 1) { transport.device.resume("owner", any()) }
            runCurrent()
            assertEquals(listOf("get_state", "get_messages", "prompt", "abort"), transport.commands().map { it.type })
            verify(exactly = 1) { transport.device.resume("owner", any()) }
            transport.session.close()
            runCurrent()
            stopping.await().assertFailure()
            verify(exactly = 1) { transport.device.unregister("owner") }
        } finally { transport.session.close(); runCurrent() }
    }

    @Test fun stopWaitsForDeviceCleanupAndCloseDefeatsItsLateCompletion() = runTest {
        val transport = Transport(testScheduler)
        try {
            runCurrent()
            transport.ready()
            runCurrent()
            transport.session.send("Run a command").assertSuccess()
            val stopping = async(start = CoroutineStart.UNDISPATCHED) { transport.session.control(ChatControl.Stop) }
            runCurrent()
            val request = transport.commands().last()
            transport.events.send(SessionEvent(id = request.id, type = "response", command = "abort", success = true, data = transport.idle))
            runCurrent()
            assertFalse(stopping.isCompleted)
            assertEquals(ChatPhase.Finishing, transport.session.state.value.chat.phase)
            transport.session.send("Wait for cleanup").assertFailure()
            transport.session.close()
            runCurrent()
            stopping.await().assertFailure()
            val closed = transport.session.state.value
            transport.cleanup.complete()
            runCurrent()
            transport.session.awaitClosed().assertSuccess()
            assertEquals(closed.copy(status = ConversationStatus.Closed(Result.Success(Unit))), transport.session.state.value)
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
            transport.session.send("Rejected after failure").assertFailure()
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
        private val sent = mutableListOf<SessionCommand>()
        private val deviceState = MutableStateFlow<DeviceState>(Readiness.Ready(DeviceControlState()))
        private val released = Job().apply { complete() }
        val device = mockk<AndroidDeviceControl> {
            every { state } returns deviceState
            every { register(any(), any()) } returns "owner"
            every { resume(any(), any()) } just Runs
            every { finish(any()) } returns cleanup
            every { unregister(any()) } returns released
        }
        private val worker = AgentWorkerId("worker")
        private val host = mockk<AgentHostGateway> {
            coEvery { open(any(), any(), any(), any(), any()) } returns Result.Success(worker)
            every { events(worker) } returns events.receiveAsFlow().map {
                appJson.encodeToJsonElement(SessionEvent.serializer(), it).jsonObject
            }
            every { send(worker, any()) } answers {
                sent.add(appJson.decodeFromJsonElement(SessionCommand.serializer(), secondArg()))
                Result.Success(Unit)
            }
            every { close(worker) } answers { events.close(); Unit }
            coEvery { awaitClosed(worker) } returns Result.Success(Unit)
        }
        val session = conversationSession(deviceControl = device, host = host,
            ioDispatcher = StandardTestDispatcher(scheduler))

        fun commands() = sent.toList()

        suspend fun ready() {
            val command = commands().single { it.type == "get_messages" }
            events.send(SessionEvent(id = command.id, type = "response", command = command.type, success = true, data = idle))
        }
    }
}
