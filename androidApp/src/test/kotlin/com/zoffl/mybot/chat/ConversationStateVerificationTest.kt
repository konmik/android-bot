package com.zoffl.mybot.chat

import com.zoffl.mybot.gateway.runtime.PiSessionGateway
import com.zoffl.mybot.gateway.runtime.PiSessionRequest
import com.zoffl.mybot.gateway.runtime.SessionEvent
import com.zoffl.mybot.gateway.runtime.SessionResponseData
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ConversationDeviceLease
import com.zoffl.mybot.stateful.chat.ConversationDeviceLeasePhase
import com.zoffl.mybot.stateful.chat.ConversationDeviceLeaseState
import com.zoffl.mybot.stateful.chat.ConversationOrigin
import com.zoffl.mybot.stateful.chat.ConversationSession
import com.zoffl.mybot.stateful.chat.ConversationStatus
import com.zoffl.mybot.util.Result
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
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
            assertFalse(fixture.session.send("Wait for history"))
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
                Result.Success(fixture.promptRequest)
            }
            assertTrue(fixture.session.send("Publish after admission"))
            val submitted = fixture.session.state.value
            assertEquals(ChatPhase.Responding, submitted.chat.phase)
            assertEquals("prompt", submitted.submission?.id)
            assertEquals("prompt", submitted.lastSubmittedPromptId)
            assertEquals("Publish after admission", submitted.chat.messages.single().text)
            verify(exactly = 1) { fixture.device.resume(ConversationOrigin.OpenChat) }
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
            assertFalse(fixture.session.send("Keep this draft"))
            val failed = fixture.session.state.value
            assertEquals(ConversationStatus.Failed("The session rejected admission."), failed.status)
            assertEquals(ChatPhase.Failed, failed.chat.phase)
            assertTrue(failed.chat.messages.isEmpty())
            assertNull(failed.submission)
            assertNull(failed.lastSubmittedPromptId)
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
            assertEquals(ConversationStatus.Failed("First failure"), failed.status)
            fixture.ready()
            fixture.emit(SessionEvent(type = "snapshot", data = fixture.idle.copy(isBusy = true, isStreaming = true, activity = "working")))
            fixture.emit(SessionEvent(type = "fatal", error = "Later failure"))
            fixture.deviceState.value = ConversationDeviceLeaseState(requiresAccess = true)
            runCurrent()
            assertEquals(failed, fixture.session.state.value)
            assertFalse(fixture.session.send("After failure"))
            verify(exactly = 0) { fixture.gateway.prompt(any()) }
        } finally { fixture.session.close(); runCurrent() }
    }

    @Test fun closedSessionRejectsLaterNativeEvents() = runTest {
        val fixture = Fixture(testScheduler)
        fixture.ready()
        fixture.session.close()
        runCurrent()
        val closed = fixture.session.state.value
        assertEquals(ConversationStatus.Closed, closed.status)
        fixture.emit(SessionEvent(type = "snapshot", data = fixture.idle.copy(isBusy = true, isStreaming = true, activity = "working")))
        fixture.ready()
        fixture.emit(SessionEvent(type = "fatal", error = "After close"))
        assertEquals(closed, fixture.session.state.value)
        assertFalse(fixture.session.send("After close"))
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
            }
            val delivered = backgroundScope.async(start = CoroutineStart.UNDISPATCHED) {
                fixture.emit(SessionEvent(type = "snapshot", data = fixture.idle))
            }
            runCurrent()
            assertFalse(delivered.isCompleted)
            assertEquals(ChatPhase.Responding, fixture.session.state.value.chat.phase)
            assertFalse(fixture.session.send("Wait for device cleanup"))
            fixture.session.close()
            runCurrent()
            val closed = fixture.session.state.value
            cleanup.complete(Unit)
            delivered.await()
            assertEquals(closed, fixture.session.state.value)
        } finally { cleanup.complete(Unit); fixture.session.close(); runCurrent() }
    }

    private class Fixture(scheduler: TestCoroutineScheduler, requiresAccess: Boolean = false) {
        val idle = SessionResponseData(thinkingLevel = "off", activity = "idle", activityMessage = "")
        val deviceState = MutableStateFlow(ConversationDeviceLeaseState(requiresAccess = requiresAccess))
        private val receive = slot<suspend (SessionEvent) -> Unit>()
        private val promptCompletion = CompletableDeferred<Result<SessionEvent, String>>()
        val promptRequest = PiSessionRequest("prompt", promptCompletion)
        val gateway = mockk<PiSessionGateway> {
            every { start(capture(receive)) } just Runs
            every { prompt(any()) } returns Result.Success(promptRequest)
            every { close() } just Runs
            coEvery { awaitClosed(any()) } returns Result.Success(Unit)
        }
        val device = mockk<ConversationDeviceLease> {
            every { state } returns deviceState
            every { resume(any()) } just Runs
            coEvery { finish() } returns Unit
            coEvery { close() } coAnswers {
                deviceState.value = ConversationDeviceLeaseState(phase = ConversationDeviceLeasePhase.Closed)
            }
            coEvery { awaitClosed() } returns Unit
        }
        val session = ConversationSession(gateway, device, StandardTestDispatcher(scheduler).limitedParallelism(1))

        suspend fun emit(event: SessionEvent) = receive.captured(event)

        suspend fun ready() = emit(SessionEvent(id = "history", type = "response", command = "get_messages", success = true, data = idle))
    }
}
