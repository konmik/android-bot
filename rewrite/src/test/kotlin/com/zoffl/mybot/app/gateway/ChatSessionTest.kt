package com.zoffl.mybot.app.gateway

import com.zoffl.mybot.app.util.AppDispatchers
import com.zoffl.mybot.app.util.Result
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChatSessionTest {
    private val directory = "/projects/example/chat"

    @Test
    fun registryReusesSessionInstancePerProject() = runTest {
        val env = environment(this)

        val first = env.registry.session("example")
        val second = env.registry.session("example")

        assertSame(first, second)
        assertEquals(ChatSessionState.Loading, first.state.value)
    }

    @Test
    fun openIsIdempotentWhenAlreadyReadyOrDisconnected() = runTest {
        val env = environment(this)
        val loaded = PiSessionState("session")
        env.sessions.value = PiSessionsState(byDirectory = mapOf(directory to loaded))
        val readySession = env.registry.session("example")
        assertEquals(ChatSessionState.Ready(loaded, ChatSessionActivity.Idle), readySession.state.value)
        assertEquals(Result.Success(Unit), readySession.open())
        coVerify(exactly = 0) { env.storage.openChatDirectory(any()) }
        coVerify(exactly = 0) { env.pi.openSession(any()) }

        env.sessions.value = PiSessionsState(error = "Host crashed")
        val disconnectedSession = env.registry.session("other")
        assertEquals(ChatSessionState.Disconnected("Host crashed"), disconnectedSession.state.value)
        assertEquals(Result.Failure("Host crashed"), disconnectedSession.open())
        coVerify(exactly = 0) { env.storage.openChatDirectory(any()) }
    }

    @Test
    fun openExcludesConcurrentCallsPublishesReadyBeforeReturningAndRetriesAfterFailure() = runTest {
        val env = environment(this)
        val release = MutableStateFlow(false)
        coEvery { env.pi.openSession(directory) } coAnswers {
            release.first { it }
            Result.Failure("Opening failed")
        }
        val session = env.registry.session("example")

        var firstResult: Result<Unit, String>? = null
        val first = launch { firstResult = session.open() }
        runCurrent()
        assertEquals(ChatSessionState.Opening, session.state.value)
        assertEquals(Result.Failure("A request is already in progress."), session.open())

        release.value = true
        first.join()
        assertEquals(Result.Failure("Opening failed"), firstResult)
        assertEquals(ChatSessionState.OpenFailed("Opening failed"), session.state.value)

        val opened = PiSessionState("opened")
        coEvery { env.pi.openSession(directory) } coAnswers {
            env.sessions.value = PiSessionsState(byDirectory = mapOf(directory to opened))
            Result.Success(opened)
        }
        assertEquals(Result.Success(Unit), session.open())
        assertEquals(ChatSessionState.Ready(opened, ChatSessionActivity.Idle), session.state.value)
    }

    @Test
    fun openTimesOutInOwnerScopeAndSurvivesCallerCancellation() = runTest {
        val env = environment(this)
        val release = MutableStateFlow(false)
        val opened = PiSessionState("opened")
        coEvery { env.storage.openChatDirectory("example") } coAnswers {
            release.first { it }
            Result.Success(directory)
        }
        coEvery { env.pi.openSession(directory) } coAnswers {
            env.sessions.value = PiSessionsState(byDirectory = mapOf(directory to opened))
            Result.Success(opened)
        }
        val session = env.registry.session("example")

        val caller = launch { session.open() }
        runCurrent()
        caller.cancelAndJoin()
        assertEquals(ChatSessionState.Opening, session.state.value)

        release.value = true
        runCurrent()
        assertEquals(ChatSessionState.Ready(opened, ChatSessionActivity.Idle), session.state.value)

        val timedOutEnv = environment(this)
        val never = MutableStateFlow(false)
        coEvery { timedOutEnv.storage.openChatDirectory("example") } coAnswers {
            never.first { it }
            Result.Success(directory)
        }
        val slow = timedOutEnv.registry.session("example")
        var timeoutResult: Result<Unit, String>? = null
        val opening = launch { timeoutResult = slow.open() }
        runCurrent()
        advanceTimeBy(16_000)
        opening.join()
        assertEquals(Result.Failure("Opening the chat timed out."), timeoutResult)
        assertEquals(ChatSessionState.OpenFailed("Opening the chat timed out."), slow.state.value)
    }

    @Test
    fun submitPromptRequiresReadyAndDoesNotOverwriteOpenFailed() = runTest {
        val env = environment(this)
        coEvery { env.pi.openSession(directory) } returns Result.Failure("Opening failed")
        val session = env.registry.session("example")
        session.open()

        assertEquals(Result.Failure("Chat is not ready."), session.submitPrompt("   "))
        assertEquals(ChatSessionState.OpenFailed("Opening failed"), session.state.value)
    }

    @Test
    fun submitPromptPublishesBlankAndRpcFailuresBeforeReturningAndClearsPendingPromptOnPiUpdate() = runTest {
        val env = environment(this)
        val initial = PiSessionState("session")
        env.sessions.value = PiSessionsState(byDirectory = mapOf(directory to initial))
        val session = env.registry.session("example")

        assertEquals(Result.Failure("Enter a message."), session.submitPrompt("   "))
        assertEquals(
            ChatSessionActivity.SendError("Enter a message."),
            (session.state.value as ChatSessionState.Ready).activity,
        )

        coEvery { env.pi.prompt(directory, "Hello") } returns Result.Failure("Send failed")
        assertEquals(Result.Failure("Send failed"), session.submitPrompt("Hello"))
        assertEquals(
            ChatSessionActivity.SendError("Send failed"),
            (session.state.value as ChatSessionState.Ready).activity,
        )

        coEvery { env.pi.prompt(directory, "Hello") } returns Result.Success("p1")
        assertEquals(Result.Success("p1"), session.submitPrompt("Hello"))
        assertEquals(
            ChatSessionActivity.PendingPrompt("p1"),
            (session.state.value as ChatSessionState.Ready).activity,
        )
        assertEquals(Result.Failure("A request is already in progress."), session.submitPrompt("Duplicate"))

        env.sessions.value = PiSessionsState(
            byDirectory = mapOf(directory to initial.copy(busy = true, prompt = PiPromptState.Running("p1"))),
        )
        runCurrent()
        assertEquals(ChatSessionActivity.Idle, (session.state.value as ChatSessionState.Ready).activity)

        env.sessions.value = PiSessionsState(
            byDirectory = mapOf(directory to initial.copy(busy = false, prompt = PiPromptState.Finished("p1"))),
        )
        runCurrent()
        env.sessions.value = PiSessionsState(
            byDirectory = mapOf(directory to initial.copy(busy = false, prompt = PiPromptState.Finished("p2"))),
        )
        runCurrent()
        assertEquals(ChatSessionActivity.Idle, (session.state.value as ChatSessionState.Ready).activity)
    }

    @Test
    fun submitPromptSurvivesCallerCancellationAndTimesOutInOwnerScope() = runTest {
        val env = environment(this)
        val release = MutableStateFlow(false)
        env.sessions.value = PiSessionsState(byDirectory = mapOf(directory to PiSessionState("session")))
        coEvery { env.pi.prompt(directory, "Hello") } coAnswers {
            release.first { it }
            Result.Failure("Send failed")
        }
        val session = env.registry.session("example")

        val caller = launch { session.submitPrompt("Hello") }
        runCurrent()
        assertEquals(ChatSessionActivity.Sending, (session.state.value as ChatSessionState.Ready).activity)
        caller.cancelAndJoin()

        release.value = true
        runCurrent()
        assertEquals(
            ChatSessionActivity.SendError("Send failed"),
            (session.state.value as ChatSessionState.Ready).activity,
        )

        val never = MutableStateFlow(false)
        coEvery { env.pi.prompt(directory, "Stall") } coAnswers {
            never.first { it }
            Result.Success("never")
        }
        var timeoutResult: Result<String, String>? = null
        val stalled = launch { timeoutResult = session.submitPrompt("Stall") }
        runCurrent()
        advanceTimeBy(16_000)
        stalled.join()
        assertEquals(Result.Failure("Pi did not reply in time."), timeoutResult)
        assertEquals(
            ChatSessionActivity.SendError("Pi did not reply in time."),
            (session.state.value as ChatSessionState.Ready).activity,
        )
    }

    @Test
    fun requestStopPromptExcludesDuplicatesRejectsLateFailureWhenStoppingAndSurvivesCancellation() = runTest {
        val env = environment(this)
        val release = MutableStateFlow(false)
        val running = PiSessionState("session", busy = true, prompt = PiPromptState.Running("p1"))
        env.sessions.value = PiSessionsState(byDirectory = mapOf(directory to running))
        coEvery { env.pi.cancelPrompt(directory, "p1") } coAnswers {
            release.first { it }
            Result.Failure("Stop failed")
        }
        val session = env.registry.session("example")

        val caller = launch { session.requestStopPrompt("p1") }
        runCurrent()
        assertEquals(Result.Failure("A request is already in progress."), session.requestStopPrompt("p1"))
        coVerify(exactly = 1) { env.pi.cancelPrompt(directory, "p1") }

        caller.cancelAndJoin()
        env.sessions.value = PiSessionsState(
            byDirectory = mapOf(directory to running.copy(prompt = PiPromptState.Stopping("p1"))),
        )
        release.value = true
        runCurrent()
        assertEquals(ChatSessionActivity.Idle, (session.state.value as ChatSessionState.Ready).activity)
    }

    private fun environment(scope: TestScope): Environment {
        val sessions = MutableStateFlow(PiSessionsState())
        val storage = mockk<ProjectStorage>()
        val pi = mockk<PiGateway>()
        val io = StandardTestDispatcher(scope.testScheduler)
        val dispatchers = mockk<AppDispatchers>()
        every { dispatchers.io } returns io
        every { pi.state } returns sessions
        coEvery { storage.openChatDirectory("example") } returns Result.Success(directory)
        coEvery { pi.openSession(directory) } coAnswers {
            val session = PiSessionState("session")
            sessions.value = PiSessionsState(byDirectory = mapOf(directory to session))
            Result.Success(session)
        }
        return Environment(
            sessions = sessions,
            storage = storage,
            pi = pi,
            registry = ChatSessionRegistry(storage, pi, dispatchers),
        )
    }

    private class Environment(
        val sessions: MutableStateFlow<PiSessionsState>,
        val storage: ProjectStorage,
        val pi: PiGateway,
        val registry: ChatSessionRegistry,
    )
}
