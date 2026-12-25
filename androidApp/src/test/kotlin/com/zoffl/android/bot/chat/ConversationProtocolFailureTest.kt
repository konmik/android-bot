package com.zoffl.android.bot.chat

import android.app.Application
import com.zoffl.android.bot.DeviceTestOwners
import com.zoffl.android.bot.fixtures.conversationSession
import com.zoffl.android.bot.gateway.runtime.AgentHostGateway
import com.zoffl.android.bot.gateway.runtime.ChatPrompt
import com.zoffl.android.bot.gateway.runtime.HostSessionKey
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.chat.ChatPhase
import com.zoffl.android.bot.stateful.chat.chatPhaseOf
import com.zoffl.android.bot.gateway.runtime.hostEventEnvelope
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.UiText
import com.zoffl.android.bot.util.map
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
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.zoffl.android.bot.stateful.chat.data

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
            assertEquals(ChatPhase.Failed, chatPhaseOf(failed))
            assertEquals(UiText.Literal(error), failed.data.error)
            fixture.assertReleased()
        } finally { fixture.session.retire() }
    }

    @Test
    fun startupFailureKeepsItsErrorWhenTransportCleanupAlsoFails() = runTest {
        val fixture = Transport(StandardTestDispatcher(testScheduler), flowOf(Result.Failure("Pipe is closed")), closureFailure = "Cleanup failed")
        try {
            fixture.session.open().assertSuccess()
            runCurrent()
            assertEquals(ChatPhase.Failed, chatPhaseOf(fixture.session.state.value.chat))
            assertEquals(UiText.Literal("Pipe is closed"), fixture.session.state.value.chat.data.error)
            fixture.assertReleased()
            fixture.session.unload().assertFailure()
            assertEquals(UiText.Literal("Pipe is closed"), fixture.session.state.value.chat.data.error)
        } finally { fixture.session.retire() }
    }

    @Test
    fun eventDeliveryFailurePublishesItsError() = runTest {
        for (message in listOf("Protocol read failed", null)) {
            val fixture = Transport(StandardTestDispatcher(testScheduler), flow { throw IOException(message) })
            try {
                fixture.session.open().assertSuccess()
                runCurrent()
                assertEquals(ChatPhase.Failed, chatPhaseOf(fixture.session.state.value.chat))
                assertEquals(UiText.Literal(message ?: "Could not start the session."), fixture.session.state.value.chat.data.error)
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
            assertEquals(ChatPhase.Failed, chatPhaseOf(fixture.session.state.value.chat))
            assertEquals(UiText.Literal("The agent session stopped."), fixture.session.state.value.chat.data.error)
            fixture.assertReleased()
        } finally { fixture.session.retire() }
    }

    @Test
    fun aWorkerAcquiredAfterCloseIsReleasedWithoutSendingOrReading() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val device = DeviceTestOwners(dispatcher).deviceControl
        val release = CompletableDeferred<Unit>()
        val worker = HostSessionKey(1L)
        var owner = ""
        val host = mockk<AgentHostGateway> {
            coEvery { openSession(any(), any(), any(), any(), any()) } coAnswers {
                owner = thirdArg()
                withContext(NonCancellable) { release.await() }
                Result.Success(worker)
            }
            every { closeSession(worker) } returns Unit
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
            verify(exactly = 1) { host.closeSession(worker) }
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
        events: Flow<Result<JsonObject, String>> = emptyFlow(),
        closureFailure: String? = null,
    ) {
        private val device = DeviceTestOwners(dispatcher).deviceControl
        private var owner = ""
        private val worker = HostSessionKey(1L)
        private val host = mockk<AgentHostGateway> {
            coEvery { openSession(any(), any(), any(), any(), any()) } coAnswers {
                owner = thirdArg()
                Result.Success(worker)
            }
            every { events(worker) } returns events.map { it.map(::hostEventEnvelope) }
            every { closeSession(worker) } returns Unit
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
