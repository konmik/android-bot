package com.zoffl.mybot.chat

import android.app.Application
import com.zoffl.mybot.DeviceTestOwners
import com.zoffl.mybot.fixtures.conversationSession
import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import com.zoffl.mybot.gateway.runtime.AgentWorkerId
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    fun rejectedStartupPublishesTheAgentErrorAndRejectsFurtherWork() = runTest {
        val error = "Runtime worker operation failed. Workspace is unavailable"
        val fixture = Transport(StandardTestDispatcher(testScheduler), flowOf(buildJsonObject {
            put("type", "fatal")
            put("error", error)
        }))
        try {
            runCurrent()
            val failed = fixture.session.state.value.chat
            assertEquals(ChatPhase.Failed, failed.phase)
            assertEquals(error, failed.error)
            assertFalse(fixture.session.send("Do not send this after startup failed"))
            fixture.session.loadOlder()
            assertEquals(failed, fixture.session.state.value.chat)
            fixture.assertReleased()
        } finally { fixture.session.close() }
    }

    @Test
    fun startupWriteFailureKeepsItsErrorWhenTransportCleanupAlsoFails() = runTest {
        val fixture = Transport(StandardTestDispatcher(testScheduler), sendFailure = "Pipe is closed", closureFailure = "Cleanup failed")
        try {
            runCurrent()
            assertEquals(ChatPhase.Failed, fixture.session.state.value.chat.phase)
            assertEquals("Pipe is closed", fixture.session.state.value.chat.error)
            fixture.assertReleased()
            fixture.session.close()
            fixture.session.close()
            fixture.session.awaitClosed("startup-write").assertFailure()
            assertEquals("Pipe is closed", fixture.session.state.value.chat.error)
        } finally { fixture.session.close() }
    }

    @Test
    fun eventDeliveryFailurePublishesItsError() = runTest {
        for (message in listOf("Protocol read failed", null)) {
            val fixture = Transport(StandardTestDispatcher(testScheduler), flow { throw IOException(message) })
            try {
                runCurrent()
                assertEquals(ChatPhase.Failed, fixture.session.state.value.chat.phase)
                assertEquals(message ?: "Could not start the session.", fixture.session.state.value.chat.error)
                fixture.assertReleased()
            } finally { fixture.session.close() }
        }
    }

    @Test
    fun stoppedEventDeliveryFailsStartupAndReleasesTheDevice() = runTest {
        val fixture = Transport(StandardTestDispatcher(testScheduler))
        try {
            runCurrent()
            assertEquals(ChatPhase.Failed, fixture.session.state.value.chat.phase)
            assertEquals("The agent session stopped.", fixture.session.state.value.chat.error)
            fixture.assertReleased()
        } finally { fixture.session.close() }
    }

    @Test
    fun aWorkerAcquiredAfterCloseIsReleasedWithoutSendingOrReading() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val device = DeviceTestOwners(dispatcher).deviceControl
        val release = CompletableDeferred<Unit>()
        val worker = AgentWorkerId("late-worker")
        var owner = ""
        val host = mockk<AgentHostGateway> {
            coEvery { open(any(), any(), any(), any(), any()) } coAnswers {
                owner = thirdArg()
                withContext(NonCancellable) { release.await() }
                Result.Success(worker)
            }
            every { close(worker) } returns Unit
            coEvery { awaitClosed(worker) } returns Result.Success(Unit)
        }
        val session = conversationSession(deviceControl = device, host = host, ioDispatcher = dispatcher)
        try {
            runCurrent()
            assertTrue(owner.isNotEmpty())
            session.close()
            runCurrent()
            device.displayPolicy(owner).assertSuccess()
            release.complete(Unit)
            runCurrent()
            session.awaitClosed("late-connection").assertSuccess()
            assertEquals("invalid_owner", device.displayPolicy(owner).assertFailure().code)
            verify(exactly = 1) { host.close(worker) }
            verify(exactly = 0) { host.events(any()) }
            verify(exactly = 0) { host.send(any(), any()) }
            assertFalse(session.send("Rejected after close"))
        } finally {
            release.complete(Unit)
            session.close()
        }
    }

    private class Transport(
        dispatcher: CoroutineDispatcher,
        events: Flow<JsonObject> = emptyFlow(),
        sendFailure: String? = null,
        closureFailure: String? = null,
    ) {
        private val device = DeviceTestOwners(dispatcher).deviceControl
        private var owner = ""
        private val worker = AgentWorkerId("worker")
        private val host = mockk<AgentHostGateway> {
            coEvery { open(any(), any(), any(), any(), any()) } coAnswers {
                owner = thirdArg()
                Result.Success(worker)
            }
            every { events(worker) } returns events
            every { send(worker, any()) } answers {
                sendFailure?.let { Result.Failure(it) } ?: Result.Success(Unit)
            }
            every { close(worker) } returns Unit
            coEvery { awaitClosed(worker) } returns (closureFailure?.let { Result.Failure(it) } ?: Result.Success(Unit))
        }
        val session = conversationSession(deviceControl = device, host = host, ioDispatcher = dispatcher)

        fun assertReleased() {
            assertEquals("invalid_owner", device.displayPolicy(owner).assertFailure().code)
        }
    }
}
