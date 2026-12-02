package com.zoffl.mybot.app.stateful

import com.zoffl.mybot.app.gateway.pi.PiGateway
import com.zoffl.mybot.app.gateway.pi.PiMessage
import com.zoffl.mybot.app.gateway.pi.PiMessagePart
import com.zoffl.mybot.app.gateway.pi.PiMessageRole
import com.zoffl.mybot.app.gateway.pi.PiPromptState
import com.zoffl.mybot.app.gateway.pi.PiSessionState
import com.zoffl.mybot.app.gateway.pi.PiSessionsSnapshot
import com.zoffl.mybot.app.util.AppDispatchers
import com.zoffl.mybot.app.util.Result
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PiSessionStoreTest {
    @Test
    fun projectsGatewaySnapshotsAndConnectionErrorsIntoState() = runTest {
        val updates = MutableStateFlow(PiSessionsSnapshot())
        val gateway = mockk<PiGateway> { every { this@mockk.updates } returns updates }
        val dispatcher = StandardTestDispatcher(testScheduler)
        val dispatchers = mockk<AppDispatchers> { every { io } returns dispatcher }
        val store = PiSessionStore(gateway, dispatchers)

        runCurrent()
        assertEquals(PiSessionsState(), store.state.value)

        val directory = "/projects/example"
        val active = PiSessionState(
            sessionId = "s1",
            messages = listOf(PiMessage(PiMessageRole.User, listOf(PiMessagePart.Text("Hello")))),
            isBusy = true,
            prompt = PiPromptState.Running("p1"),
        )
        updates.value = PiSessionsSnapshot(sessionsByDirectory = mapOf(directory to active))
        runCurrent()
        assertEquals(PiSessionsState(sessionsByDirectory = mapOf(directory to active)), store.state.value)

        val disconnected = active.copy(isBusy = false, prompt = null)
        updates.value = PiSessionsSnapshot(
            sessionsByDirectory = mapOf(directory to disconnected),
            connectionError = "Pi closed its output.",
        )
        runCurrent()
        assertEquals(
            PiSessionsState(
                sessionsByDirectory = mapOf(directory to disconnected),
                connectionError = "Pi closed its output.",
            ),
            store.state.value,
        )
    }

    @Test
    fun forwardsCommandsToGateway() = runTest {
        val directory = "/projects/example"
        val session = PiSessionState("s1")
        val gateway = mockk<PiGateway> {
            every { updates } returns MutableStateFlow(PiSessionsSnapshot())
            coEvery { openSession(directory) } returns Result.Success(session)
            coEvery { startPrompt(directory, "Hello") } returns Result.Success("p1")
            coEvery { cancelPrompt(directory, "p1") } returns Result.Success(Unit)
        }
        val dispatcher = StandardTestDispatcher(testScheduler)
        val dispatchers = mockk<AppDispatchers> { every { io } returns dispatcher }
        val store = PiSessionStore(gateway, dispatchers)

        assertEquals(Result.Success(session), store.openSession(directory))
        assertEquals(Result.Success("p1"), store.startPrompt(directory, "Hello"))
        assertEquals(Result.Success(Unit), store.cancelPrompt(directory, "p1"))
        coVerify(exactly = 1) { gateway.openSession(directory) }
        coVerify(exactly = 1) { gateway.startPrompt(directory, "Hello") }
        coVerify(exactly = 1) { gateway.cancelPrompt(directory, "p1") }
    }
}
