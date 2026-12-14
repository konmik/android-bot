package com.zoffl.mybot.chat

import android.app.Application
import com.zoffl.mybot.DeviceTestOwners
import com.zoffl.mybot.fixtures.conversationSession
import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import com.zoffl.mybot.gateway.runtime.AgentSessionId
import com.zoffl.mybot.gateway.runtime.SessionEvent
import com.zoffl.mybot.gateway.runtime.encodeSessionFrames
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatPrompt
import com.zoffl.mybot.util.Result
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
class ConversationProtocolFailureTest {
    @Test
    fun rejectedStartupPublishesTheAgentErrorAndReleasesDeviceOwner() = runTest {
        val error = "Runtime worker operation failed. Workspace is unavailable"
        val fixture = Transport(StandardTestDispatcher(testScheduler), flowOf(Result.Failure(error)))
        try {
            fixture.session.open().assertSuccess()
            runCurrent()
            val failed = fixture.session.state.value.chat
            assertEquals(ChatPhase.Failed, failed.phase)
            assertEquals(error, failed.error)
            fixture.assertReleased()
        } finally { fixture.session.retire() }
    }

    @Test
    fun startupFailureKeepsItsErrorWhenTransportCleanupAlsoFails() = runTest {
        val fixture = Transport(StandardTestDispatcher(testScheduler), flowOf(Result.Failure("Pipe is closed")), closureFailure = "Cleanup failed")
        try {
            fixture.session.open().assertSuccess()
            runCurrent()
            assertEquals(ChatPhase.Failed, fixture.session.state.value.chat.phase)
            assertEquals("Pipe is closed", fixture.session.state.value.chat.error)
            fixture.assertReleased()
            fixture.session.unload().assertFailure()
            assertEquals("Pipe is closed", fixture.session.state.value.chat.error)
        } finally { fixture.session.retire() }
    }

    @Test
    fun eventDeliveryFailurePublishesItsError() = runTest {
        for (message in listOf("Protocol read failed", null)) {
            val fixture = Transport(StandardTestDispatcher(testScheduler), flow { throw IOException(message) })
            try {
                fixture.session.open().assertSuccess()
                runCurrent()
                assertEquals(ChatPhase.Failed, fixture.session.state.value.chat.phase)
                assertEquals(message ?: "Could not start the session.", fixture.session.state.value.chat.error)
                fixture.assertReleased()
            } finally { fixture.session.retire() }
        }
    }

    @Test
    fun stoppedEventDeliveryFailsStartupAndReleasesTheDevice() = runTest {
        val fixture = Transport(StandardTestDispatcher(testScheduler))
        try {
            fixture.session.open().assertSuccess()
            runCurrent()
            assertEquals(ChatPhase.Failed, fixture.session.state.value.chat.phase)
            assertEquals("The agent session stopped.", fixture.session.state.value.chat.error)
            fixture.assertReleased()
        } finally { fixture.session.retire() }
    }

    @Test
    fun aWorkerAcquiredAfterCloseIsReleasedWithoutSendingOrReading() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val device = DeviceTestOwners(dispatcher).deviceControl
        val release = CompletableDeferred<Unit>()
        val worker = AgentSessionId("late-worker")
        var owner = ""
        val host = mockk<AgentHostGateway> {
            coEvery { open(any(), any(), any(), any(), any(), any()) } coAnswers {
                owner = thirdArg()
                withContext(NonCancellable) { release.await() }
                Result.Success(worker)
            }
            every { close(worker) } returns Unit
            coEvery { awaitClosed(worker) } returns Result.Success(Unit)
        }
        val session = conversationSession(deviceControl = device, host = host, ioDispatcher = dispatcher)
        try {
            session.open().assertSuccess()
            runCurrent()
            assertTrue(owner.isNotEmpty())
            val retiring = async { session.retire() }
            runCurrent()
            device.displayPolicy(owner).assertSuccess()
            release.complete(Unit)
            runCurrent()
            retiring.await().assertSuccess()
            assertEquals("invalid_owner", device.displayPolicy(owner).assertFailure().code)
            verify(exactly = 1) { host.close(worker) }
            verify(exactly = 0) { host.events(any()) }
            verify(exactly = 0) { host.send(any(), any()) }
            session.send(ChatPrompt("Rejected after close", emptyList())).assertFailure()
        } finally {
            release.complete(Unit)
            session.retire()
        }
    }

    private class Transport(
        dispatcher: CoroutineDispatcher,
        events: Flow<Result<SessionEvent, String>> = emptyFlow(),
        closureFailure: String? = null,
    ) {
        private val device = DeviceTestOwners(dispatcher).deviceControl
        private var owner = ""
        private val worker = AgentSessionId("worker")
        private val host = mockk<AgentHostGateway> {
            coEvery { open(any(), any(), any(), any(), any(), any()) } coAnswers {
                owner = thirdArg()
                Result.Success(worker)
            }
            every { events(worker) } returns events.encodeSessionFrames()
            every { close(worker) } returns Unit
            coEvery { awaitClosed(worker) } coAnswers {
                closureFailure?.let { Result.Failure(it) } ?: Result.Success(Unit)
            }
        }
        val session = conversationSession(deviceControl = device, host = host, ioDispatcher = dispatcher)

        fun assertReleased() {
            assertEquals("invalid_owner", device.displayPolicy(owner).assertFailure().code)
        }
    }
}
