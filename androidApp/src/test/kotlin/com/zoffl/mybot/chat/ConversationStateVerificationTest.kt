package com.zoffl.mybot.chat

import android.app.Application
import com.zoffl.mybot.fixtures.conversationSession
import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import com.zoffl.mybot.gateway.runtime.AgentSessionId
import com.zoffl.mybot.gateway.runtime.SessionCommand
import com.zoffl.mybot.gateway.runtime.SessionContent
import com.zoffl.mybot.gateway.runtime.SessionEvent
import com.zoffl.mybot.gateway.runtime.SessionMessage
import com.zoffl.mybot.gateway.runtime.SessionResponseData
import com.zoffl.mybot.gateway.runtime.encodeSessionFrames
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.stateful.chat.ChatControl
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatPrompt
import com.zoffl.mybot.stateful.chat.text
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.stateful.device.DeviceControlSetupState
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
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.decodeFromJsonElement
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ConversationStateVerificationTest {
    @Test fun commandAdmissionPrecedesSubmittedStatePublication() = runTest {
        val fixture = Fixture(testScheduler)
        try {
            fixture.session.open().assertSuccess()
            fixture.ready()
            fixture.onSend = {
                assertEquals(ChatPhase.Ready, fixture.session.state.value.chat.phase)
                assertTrue(fixture.session.state.value.chat.messages.isEmpty())
                Result.Success(Unit)
            }
            fixture.session.send(ChatPrompt("Publish after admission", emptyList())).assertSuccess()
            val submitted = fixture.session.state.value
            assertEquals(ChatPhase.Responding, submitted.chat.phase)
            assertEquals("Publish after admission", submitted.chat.messages.single().text)
            verify(exactly = 1) { fixture.device.resume("owner", any()) }
        } finally { fixture.session.retire(); runCurrent() }
    }

    @Test fun failedAdmissionDoesNotPublishSubmittedState() = runTest {
        val fixture = Fixture(testScheduler)
        try {
            fixture.session.open().assertSuccess()
            fixture.ready()
            fixture.onSend = {
                assertEquals(ChatPhase.Ready, fixture.session.state.value.chat.phase)
                Result.Failure("The session rejected admission.")
            }
            fixture.session.send(ChatPrompt("Keep this draft", emptyList())).assertFailure()
            val failed = fixture.session.state.value
            assertEquals(ChatPhase.Failed, failed.chat.phase)
            assertEquals("The session rejected admission.", failed.chat.error)
            assertTrue(failed.chat.messages.isEmpty())
        } finally { fixture.session.retire(); runCurrent() }
    }

    @Test fun clearReturnsAfterPublishingEmptyHistory() = runTest {
        val fixture = Fixture(testScheduler)
        try {
            fixture.session.open().assertSuccess()
            fixture.ready()
            fixture.emit(SessionEvent(type = "snapshot", data = fixture.idle.copy(messages = listOf(
                SessionMessage("user", listOf(SessionContent("text", text = "Keep until clear")), id = "saved"),
            ))))
            assertEquals("Keep until clear", fixture.session.state.value.chat.messages.single().text)
            fixture.replyToClear = true
            withContext(fixture.dispatcher) {
                fixture.session.control(ChatControl.Clear).assertSuccess()
                assertTrue(fixture.session.state.value.chat.messages.isEmpty())
            }
        } finally { fixture.session.retire(); runCurrent() }
    }

    @Test fun deviceAccessUsesTheSameInitialAndObservedProjection() = runTest {
        val fixture = Fixture(testScheduler, requiresAccess = true)
        try {
            fixture.session.open().assertSuccess()
            runCurrent()
            assertTrue(fixture.session.state.value.chat.requiresDeviceControlAccess)
            fixture.deviceState.value = Readiness.Ready(DeviceControlState())
            runCurrent()
            assertFalse(fixture.session.state.value.chat.requiresDeviceControlAccess)
            fixture.deviceState.value = Readiness.Partial(DeviceControlSetupState(accessRequiredOwners = setOf("owner")))
            runCurrent()
            assertTrue(fixture.session.state.value.chat.requiresDeviceControlAccess)
        } finally { fixture.session.retire(); runCurrent() }
    }

    @Test fun terminalFailureRejectsLaterNativeAndDependencyEvents() = runTest {
        val fixture = Fixture(testScheduler)
        try {
            fixture.session.open().assertSuccess()
            fixture.ready()
            fixture.emit(SessionEvent(type = "fatal", error = "First failure"))
            runCurrent()
            val failed = fixture.session.state.value
            assertEquals(ChatPhase.Failed, failed.chat.phase)
            assertEquals("First failure", failed.chat.error)
            fixture.ready()
            fixture.emit(SessionEvent(type = "snapshot", data = fixture.idle.copy(isBusy = true, isStreaming = true, activity = "working")))
            fixture.emit(SessionEvent(type = "fatal", error = "Later failure"))
            fixture.deviceState.value = Readiness.Partial(DeviceControlSetupState(accessRequiredOwners = setOf("owner")))
            runCurrent()
            assertEquals(failed, fixture.session.state.value)
        } finally { fixture.session.retire(); runCurrent() }
    }

    @Test fun closedSessionRejectsLaterNativeEvents() = runTest {
        val fixture = Fixture(testScheduler)
        fixture.session.open().assertSuccess()
        fixture.ready()
        fixture.session.retire().assertSuccess()
        runCurrent()
        val closed = fixture.session.state.value
        assertFalse(closed.loaded)
        fixture.emit(SessionEvent(type = "snapshot", data = fixture.idle.copy(isBusy = true, isStreaming = true, activity = "working")))
        fixture.ready()
        fixture.emit(SessionEvent(type = "fatal", error = "After close"))
        assertEquals(closed, fixture.session.state.value)
        fixture.session.send(ChatPrompt("After close", emptyList())).assertFailure()
        verify(exactly = 0) { fixture.host.send(any(), any()) }
    }

    @Test fun closeDefeatsDelayedCleanupCompletion() = runTest {
        val fixture = Fixture(testScheduler)
        val cleanup = Job()
        try {
            fixture.session.open().assertSuccess()
            fixture.ready()
            fixture.emit(SessionEvent(type = "snapshot", data = fixture.idle.copy(isBusy = true, isStreaming = true, activity = "working")))
            every { fixture.device.finish("owner") } returns cleanup
            val delivered = backgroundScope.async(start = CoroutineStart.UNDISPATCHED) {
                fixture.emit(SessionEvent(type = "snapshot", data = fixture.idle))
            }
            runCurrent()
            assertEquals(ChatPhase.Finishing, fixture.session.state.value.chat.phase)
            fixture.session.send(ChatPrompt("Wait for device cleanup", emptyList())).assertFailure()
            val retiring = async { fixture.session.retire() }
            runCurrent()
            val closedChat = fixture.session.state.value.chat
            cleanup.complete()
            delivered.await()
            retiring.await().assertSuccess()
            assertEquals(closedChat, fixture.session.state.value.chat)
        } finally { cleanup.complete(); fixture.session.retire(); runCurrent() }
    }

    private class Fixture(private val scheduler: TestCoroutineScheduler, requiresAccess: Boolean = false) {
        val idle = SessionResponseData(thinkingLevel = "off", activity = "idle", activityMessage = "")
        val dispatcher = StandardTestDispatcher(scheduler).limitedParallelism(1)
        val deviceState = MutableStateFlow<DeviceState>(
            if (requiresAccess) Readiness.Partial(DeviceControlSetupState(accessRequiredOwners = setOf("owner")))
            else Readiness.Ready(DeviceControlState()),
        )
        private val received = Channel<Result<SessionEvent, String>>(Channel.UNLIMITED)
        private val completed = Job().apply { complete() }
        var onSend: (SessionCommand) -> Result<Unit, String> = { Result.Success(Unit) }
        var replyToClear = false
        private val worker = AgentSessionId("worker")
        val host = mockk<AgentHostGateway> {
            coEvery { open(any(), any(), any(), any(), any(), any()) } returns Result.Success(worker)
            every { events(worker) } returns received.receiveAsFlow().encodeSessionFrames()
            every { send(worker, any()) } answers {
                val command = appJson.decodeFromJsonElement<SessionCommand>(secondArg())
                if (replyToClear && command.type == "clear") {
                    check(received.trySend(Result.Success(SessionEvent(type = "snapshot", data = idle))).isSuccess)
                    check(received.trySend(Result.Success(SessionEvent(id = command.id, type = "response", command = "clear", success = true))).isSuccess)
                    Result.Success(Unit)
                } else onSend(command)
            }
            every { close(worker) } answers { received.close(); Unit }
            coEvery { awaitClosed(worker) } returns Result.Success(Unit)
        }
        val device = mockk<AndroidDeviceControl> {
            every { state } returns deviceState
            every { register(any(), any()) } returns "owner"
            every { resume(any(), any()) } just Runs
            every { finish(any()) } returns completed
            every { unregister(any()) } returns completed
        }
        val session = conversationSession(deviceControl = device, host = host, ioDispatcher = dispatcher)

        suspend fun emit(event: SessionEvent) {
            received.trySend(Result.Success(event))
            scheduler.runCurrent()
        }

        suspend fun ready() = emit(SessionEvent(type = "snapshot", data = idle))
    }
}
