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
import org.junit.Assert.assertNull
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
    fun skipsOpeningWhenAlreadyReadyOrDisconnected() = runTest {
        val env = environment(this)
        val loaded = PiSessionState("session")
        env.sessions.value = PiSessionsState(byDirectory = mapOf(directory to loaded))
        val readySession = env.registry.session("example")
        runCurrent()
        assertEquals(ChatSessionState.Ready(loaded), readySession.state.value)
        coVerify(exactly = 0) { env.storage.openChatDirectory(any()) }
        coVerify(exactly = 0) { env.pi.openSession(any()) }

        env.sessions.value = PiSessionsState(error = "Host crashed")
        val disconnectedSession = env.registry.session("other")
        runCurrent()
        assertEquals(ChatSessionState.Disconnected("Host crashed"), disconnectedSession.state.value)
        coVerify(exactly = 0) { env.storage.openChatDirectory(any()) }
        coVerify(exactly = 0) { env.pi.openSession(any()) }
    }

    @Test
    fun opensOnInitPublishesReadyOrFailureAndTimesOutInOwnerScope() = runTest {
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

        runCurrent()
        assertEquals(ChatSessionState.Loading, session.state.value)

        release.value = true
        runCurrent()
        assertEquals(ChatSessionState.Ready(opened), session.state.value)

        val failedEnv = environment(this)
        coEvery { failedEnv.pi.openSession(directory) } returns Result.Failure("Opening failed")
        val failed = failedEnv.registry.session("example")
        runCurrent()
        assertEquals(ChatSessionState.OpenFailed("Opening failed"), failed.state.value)

        val timedOutEnv = environment(this)
        val never = MutableStateFlow(false)
        coEvery { timedOutEnv.storage.openChatDirectory("example") } coAnswers {
            never.first { it }
            Result.Success(directory)
        }
        val slow = timedOutEnv.registry.session("example")
        runCurrent()
        advanceTimeBy(16_000)
        runCurrent()
        assertEquals(ChatSessionState.OpenFailed("Opening the chat timed out."), slow.state.value)
    }

    @Test
    fun lateOpenResultDoesNotReviveDisconnectedState() = runTest {
        val env = environment(this)
        val release = MutableStateFlow(false)
        coEvery { env.pi.openSession(directory) } coAnswers {
            release.first { it }
            Result.Success(PiSessionState("late"))
        }
        val session = env.registry.session("example")
        runCurrent()

        env.sessions.value = PiSessionsState(error = "Host crashed")
        runCurrent()
        assertEquals(ChatSessionState.Disconnected("Host crashed"), session.state.value)

        release.value = true
        runCurrent()
        assertEquals(ChatSessionState.Disconnected("Host crashed"), session.state.value)
    }

    @Test
    fun submitPromptDoesNotOverwriteOpenFailed() = runTest {
        val env = environment(this)
        coEvery { env.pi.openSession(directory) } returns Result.Failure("Opening failed")
        val session = env.registry.session("example")
        runCurrent()

        assertEquals(Result.Failure("Enter a message."), session.submitPrompt("   "))
        assertEquals(ChatSessionState.OpenFailed("Opening failed"), session.state.value)
    }

    @Test
    fun submitPromptPublishesBlankAndRpcFailuresAndClearsOnRunningPrompt() = runTest {
        val env = environment(this)
        val initial = PiSessionState("session")
        env.sessions.value = PiSessionsState(byDirectory = mapOf(directory to initial))
        val session = env.registry.session("example")

        assertEquals(Result.Failure("Enter a message."), session.submitPrompt("   "))
        assertEquals("Enter a message.", (session.state.value as ChatSessionState.Ready).error)

        coEvery { env.pi.prompt(directory, "Hello") } returns Result.Failure("Send failed")
        assertEquals(Result.Failure("Send failed"), session.submitPrompt("Hello"))
        assertEquals("Send failed", (session.state.value as ChatSessionState.Ready).error)

        val message = PiMessage(PiMessageRole.Assistant, listOf(PiMessagePart.Text("Earlier")))
        env.sessions.value = PiSessionsState(
            byDirectory = mapOf(directory to initial.copy(messages = listOf(message))),
        )
        runCurrent()
        assertEquals("Send failed", (session.state.value as ChatSessionState.Ready).error)

        coEvery { env.pi.prompt(directory, "Hello") } coAnswers {
            env.sessions.value = PiSessionsState(
                byDirectory = mapOf(directory to initial.copy(busy = true, prompt = PiPromptState.Running("p1"))),
            )
            Result.Success("p1")
        }
        assertEquals(Result.Success("p1"), session.submitPrompt("Hello"))
        runCurrent()
        assertNull((session.state.value as ChatSessionState.Ready).error)

        env.sessions.value = PiSessionsState(
            byDirectory = mapOf(directory to initial.copy(busy = false, prompt = PiPromptState.Finished("p1"))),
        )
        runCurrent()
        coEvery { env.pi.prompt(directory, "Again") } returns Result.Failure("Send failed")
        assertEquals(Result.Failure("Send failed"), session.submitPrompt("Again"))
        assertEquals("Send failed", (session.state.value as ChatSessionState.Ready).error)

        env.sessions.value = PiSessionsState(
            byDirectory = mapOf(directory to initial.copy(busy = false, prompt = PiPromptState.Finished("p2"))),
        )
        runCurrent()
        assertNull((session.state.value as ChatSessionState.Ready).error)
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
        caller.cancelAndJoin()

        release.value = true
        runCurrent()
        assertEquals("Send failed", (session.state.value as ChatSessionState.Ready).error)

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
        assertEquals("Pi did not reply in time.", (session.state.value as ChatSessionState.Ready).error)
    }

    @Test
    fun requestStopPromptPublishesErrorRejectsLateFailureWhenStoppingAndSurvivesCancellation() = runTest {
        val env = environment(this)
        val release = MutableStateFlow(false)
        val running = PiSessionState("session", busy = true, prompt = PiPromptState.Running("p1"))
        env.sessions.value = PiSessionsState(byDirectory = mapOf(directory to running))
        coEvery { env.pi.cancelPrompt(directory, "p1") } returns Result.Failure("Stop failed")
        val session = env.registry.session("example")

        assertEquals(Result.Failure("Stop failed"), session.requestStopPrompt("p1"))
        assertEquals("Stop failed", (session.state.value as ChatSessionState.Ready).error)

        coEvery { env.pi.cancelPrompt(directory, "p1") } coAnswers {
            release.first { it }
            Result.Failure("Late stop failed")
        }
        val caller = launch { session.requestStopPrompt("p1") }
        runCurrent()
        caller.cancelAndJoin()
        env.sessions.value = PiSessionsState(
            byDirectory = mapOf(directory to running.copy(prompt = PiPromptState.Stopping("p1"))),
        )
        runCurrent()
        release.value = true
        runCurrent()
        assertNull((session.state.value as ChatSessionState.Ready).error)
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
