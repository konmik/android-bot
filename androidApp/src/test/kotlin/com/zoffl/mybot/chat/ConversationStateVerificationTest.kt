package com.zoffl.mybot.chat

import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.gateway.runtime.PiSessionGateway
import com.zoffl.mybot.gateway.runtime.SessionContent
import com.zoffl.mybot.gateway.runtime.SessionWorkerClosure
import com.zoffl.mybot.gateway.runtime.SessionEvent
import com.zoffl.mybot.gateway.runtime.SessionControlRequest
import com.zoffl.mybot.gateway.runtime.SessionMessage
import com.zoffl.mybot.gateway.runtime.SessionResponseData
import com.zoffl.mybot.stateful.chat.ChatControl
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ConversationDeviceLease
import com.zoffl.mybot.stateful.chat.ConversationDeviceLeasePhase
import com.zoffl.mybot.stateful.chat.ConversationDeviceLeaseState
import com.zoffl.mybot.stateful.chat.ConversationSession
import com.zoffl.mybot.stateful.chat.ConversationStatus
import com.zoffl.mybot.util.Result
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ConversationStateVerificationTest {
    @Test fun successfulStateResponseAloneDoesNotAdmitPrompts() = runTest {
        val fixture = Fixture(testScheduler)
        try {
            fixture.emit(SessionEvent(id = "state", type = "response", command = "get_state", success = true, data = fixture.idle))
            assertEquals(ChatPhase.Starting, fixture.session.state.value.chat.phase)
            fixture.session.send("Wait for history").assertFailure()
            verify(exactly = 0) { fixture.gateway.prompt(any()) }
        } finally { fixture.session.close(); runCurrent() }
    }

    @Test fun commandAdmissionPrecedesSubmittedStatePublication() = runTest {
        val fixture = Fixture(testScheduler)
        try {
            fixture.ready()
            every { fixture.gateway.prompt(any()) } answers {
                assertEquals(ChatPhase.Ready, fixture.session.state.value.chat.phase)
                assertNull(fixture.session.state.value.submission)
                assertTrue(fixture.session.state.value.chat.messages.isEmpty())
                Result.Success(fixture.promptId)
            }
            fixture.session.send("Publish after admission").assertSuccess()
            val submitted = fixture.session.state.value
            assertEquals(ChatPhase.Responding, submitted.chat.phase)
            assertEquals("prompt", submitted.submission?.id)
            assertEquals("prompt", submitted.lastSubmittedPromptId)
            assertEquals("Publish after admission", submitted.chat.messages.single().text)
            coVerify(exactly = 1) { fixture.device.resume() }
        } finally { fixture.session.close(); runCurrent() }
    }

    @Test fun failedAdmissionDoesNotPublishSubmittedState() = runTest {
        val fixture = Fixture(testScheduler)
        try {
            fixture.ready()
            every { fixture.gateway.prompt(any()) } answers {
                assertEquals(ChatPhase.Ready, fixture.session.state.value.chat.phase)
                assertNull(fixture.session.state.value.submission)
                Result.Failure("The session rejected admission.")
            }
            fixture.session.send("Keep this draft").assertFailure()
            val failed = fixture.session.state.value
            assertTrue(failed.terminal)
            assertEquals(ChatPhase.Failed, failed.chat.phase)
            assertEquals("The session rejected admission.", failed.chat.error)
            assertTrue(failed.chat.messages.isEmpty())
            assertNull(failed.submission)
            assertNull(failed.lastSubmittedPromptId)
        } finally { fixture.session.close(); runCurrent() }
    }

    @Test fun immediateClearReplyPublishesEmptyHistoryBeforeReturning() = runTest {
        val fixture = Fixture(testScheduler)
        try {
            fixture.ready()
            fixture.emit(SessionEvent(type = "snapshot", data = fixture.idle.copy(messages = listOf(
                SessionMessage("user", listOf(SessionContent("text", text = "Keep until clear")), id = "saved"),
            ))))
            assertEquals("Keep until clear", fixture.session.state.value.chat.messages.single().text)
            fixture.replyToClear()
            withContext(fixture.dispatcher) {
                fixture.session.control(ChatControl.Clear).assertSuccess()
                assertTrue(fixture.session.state.value.chat.messages.isEmpty())
            }
        } finally { fixture.session.close(); runCurrent() }
    }

    @Test fun deviceAccessUsesTheSameInitialAndObservedProjection() = runTest {
        val fixture = Fixture(testScheduler, requiresAccess = true)
        try {
            assertTrue(fixture.session.state.value.chat.requiresDeviceControlAccess)
            fixture.deviceState.value = fixture.deviceState.value.copy(requiresAccess = false)
            runCurrent()
            assertFalse(fixture.session.state.value.chat.requiresDeviceControlAccess)
            fixture.deviceState.value = fixture.deviceState.value.copy(requiresAccess = true)
            runCurrent()
            assertTrue(fixture.session.state.value.chat.requiresDeviceControlAccess)
        } finally { fixture.session.close(); runCurrent() }
    }

    @Test fun terminalFailureRejectsLaterNativeAndDependencyEvents() = runTest {
        val fixture = Fixture(testScheduler)
        try {
            fixture.ready()
            fixture.emit(SessionEvent(type = "fatal", error = "First failure"))
            runCurrent()
            val failed = fixture.session.state.value
            assertTrue(failed.terminal)
            assertEquals("First failure", failed.chat.error)
            fixture.ready()
            fixture.emit(SessionEvent(type = "snapshot", data = fixture.idle.copy(isBusy = true, isStreaming = true, activity = "working")))
            fixture.emit(SessionEvent(type = "fatal", error = "Later failure"))
            fixture.deviceState.value = ConversationDeviceLeaseState(requiresAccess = true)
            runCurrent()
            assertEquals(failed, fixture.session.state.value)
            fixture.session.send("After failure").assertFailure()
            verify(exactly = 0) { fixture.gateway.prompt(any()) }
        } finally { fixture.session.close(); runCurrent() }
    }

    @Test fun closedSessionRejectsLaterNativeEvents() = runTest {
        val fixture = Fixture(testScheduler)
        fixture.ready()
        fixture.session.close()
        runCurrent()
        val closed = fixture.session.state.value
        assertEquals(ConversationStatus.Closed(Result.Success(Unit)), closed.status)
        fixture.emit(SessionEvent(type = "snapshot", data = fixture.idle.copy(isBusy = true, isStreaming = true, activity = "working")))
        fixture.ready()
        fixture.emit(SessionEvent(type = "fatal", error = "After close"))
        assertEquals(closed, fixture.session.state.value)
        fixture.session.send("After close").assertFailure()
        verify(exactly = 0) { fixture.gateway.prompt(any()) }
    }

    @Test fun closeDefeatsDelayedCleanupCompletion() = runTest {
        val fixture = Fixture(testScheduler)
        val cleanup = CompletableDeferred<Unit>()
        try {
            fixture.ready()
            fixture.emit(SessionEvent(type = "snapshot", data = fixture.idle.copy(isBusy = true, isStreaming = true, activity = "working")))
            coEvery { fixture.device.finish() } coAnswers {
                fixture.deviceState.value = fixture.deviceState.value.copy(phase = ConversationDeviceLeasePhase.Finishing)
                cleanup.await()
                Result.Success(Unit)
            }
            val delivered = backgroundScope.async(start = CoroutineStart.UNDISPATCHED) {
                fixture.emit(SessionEvent(type = "snapshot", data = fixture.idle))
            }
            runCurrent()
            assertEquals(ChatPhase.Finishing, fixture.session.state.value.chat.phase)
            fixture.session.send("Wait for device cleanup").assertFailure()
            fixture.session.close()
            runCurrent()
            val closed = fixture.session.state.value
            cleanup.complete(Unit)
            delivered.await()
            fixture.session.awaitClosed().assertSuccess()
            assertEquals(closed.copy(status = ConversationStatus.Closed(Result.Success(Unit))), fixture.session.state.value)
        } finally { cleanup.complete(Unit); fixture.session.close(); runCurrent() }
    }

    private class Fixture(private val scheduler: TestCoroutineScheduler, requiresAccess: Boolean = false) {
        val idle = SessionResponseData(thinkingLevel = "off", activity = "idle", activityMessage = "")
        val dispatcher = StandardTestDispatcher(scheduler).limitedParallelism(1)
        val deviceState = MutableStateFlow(ConversationDeviceLeaseState(requiresAccess = requiresAccess))
        private val received = Channel<SessionEvent>(Channel.UNLIMITED)
        val promptId = "prompt"
        val gateway = mockk<PiSessionGateway> {
            every { events } returns received.receiveAsFlow()
            every { start(any(), any(), any(), any()) } just Runs
            every { prompt(any()) } returns Result.Success(promptId)
            every { close() } answers { received.close(); Unit }
            coEvery { awaitClosed() } returns SessionWorkerClosure.NotOpened
        }
        val device = mockk<ConversationDeviceLease> {
            every { state } returns deviceState
            coEvery { resume() } returns Result.Success(Unit)
            coEvery { finish() } returns Result.Success(Unit)
            coEvery { close(SessionWorkerClosure.NotOpened) } coAnswers {
                deviceState.value = ConversationDeviceLeaseState(phase = ConversationDeviceLeasePhase.Closed)
                Result.Success(Unit)
            }
        }
        val session = ConversationSession(gateway, device, dispatcher)

        fun replyToClear() {
            val id = "clear"
            val reply = SessionEvent(id = id, type = "response", command = "clear", success = true, data = idle)
            every { gateway.requestControl(ChatControl.Clear) } answers {
                check(received.trySend(reply).isSuccess)
                Result.Success(SessionControlRequest(id, CompletableDeferred(Result.Success(reply))))
            }
        }

        suspend fun emit(event: SessionEvent) {
            received.trySend(event)
            scheduler.runCurrent()
        }

        suspend fun ready() = emit(SessionEvent(id = "history", type = "response", command = "get_messages", success = true, data = idle))
    }
}
