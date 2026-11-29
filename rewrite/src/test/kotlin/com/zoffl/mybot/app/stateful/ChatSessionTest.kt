package com.zoffl.mybot.app.stateful

import com.zoffl.mybot.app.gateway.PiMessage
import com.zoffl.mybot.app.gateway.PiMessagePart
import com.zoffl.mybot.app.gateway.PiMessageRole
import com.zoffl.mybot.app.gateway.PiPromptState
import com.zoffl.mybot.app.gateway.PiSessionState
import com.zoffl.mybot.app.gateway.ProjectStorage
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
    fun registryReusesSessionInstancePerProjectAndOpensOnce() = runTest {
        val env = environment(this)

        val first = env.registry.getOrCreate("example")
        runCurrent()
        val second = env.registry.getOrCreate("example")
        runCurrent()

        assertSame(first, second)
        assertEquals(ChatSessionState.Ready(PiSessionState("session")), first.state.value)
        coVerify(exactly = 1) { env.storage.ensureChatWorkingDirectory("example") }
        coVerify(exactly = 1) { env.piSessionStore.openSession(directory) }
    }

    @Test
    fun opensOnInitPublishesReadyOrFailureAndTimesOutInOwnerScope() = runTest {
        val env = environment(this)
        val release = MutableStateFlow(false)
        val opened = PiSessionState("opened")
        coEvery { env.storage.ensureChatWorkingDirectory("example") } coAnswers {
            release.first { it }
            Result.Success(directory)
        }
        coEvery { env.piSessionStore.openSession(directory) } coAnswers {
            env.sessions.value = PiSessionsState(sessionsByDirectory = mapOf(directory to opened))
            Result.Success(opened)
        }
        val session = env.registry.getOrCreate("example")

        runCurrent()
        assertEquals(ChatSessionState.Loading, session.state.value)

        release.value = true
        runCurrent()
        assertEquals(ChatSessionState.Ready(opened), session.state.value)

        val failedEnv = environment(this)
        coEvery { failedEnv.piSessionStore.openSession(directory) } returns Result.Failure("Opening failed")
        val failed = failedEnv.registry.getOrCreate("example")
        runCurrent()
        assertEquals(ChatSessionState.OpenFailed("Opening failed"), failed.state.value)

        val timedOutEnv = environment(this)
        val never = MutableStateFlow(false)
        coEvery { timedOutEnv.storage.ensureChatWorkingDirectory("example") } coAnswers {
            never.first { it }
            Result.Success(directory)
        }
        val slow = timedOutEnv.registry.getOrCreate("example")
        runCurrent()
        advanceTimeBy(16_000)
        runCurrent()
        assertEquals(ChatSessionState.OpenFailed("Opening the chat timed out."), slow.state.value)
    }

    @Test
    fun lateOpenResultDoesNotReviveDisconnectedState() = runTest {
        val env = environment(this)
        val release = MutableStateFlow(false)
        coEvery { env.piSessionStore.openSession(directory) } coAnswers {
            release.first { it }
            Result.Success(PiSessionState("late"))
        }
        val session = env.registry.getOrCreate("example")
        runCurrent()

        env.sessions.value = PiSessionsState(connectionError = "Host crashed")
        runCurrent()
        assertEquals(ChatSessionState.Disconnected("Host crashed"), session.state.value)

        release.value = true
        runCurrent()
        assertEquals(ChatSessionState.Disconnected("Host crashed"), session.state.value)
    }

    @Test
    fun submitPromptDoesNotOverwriteOpenFailed() = runTest {
        val env = environment(this)
        coEvery { env.piSessionStore.openSession(directory) } returns Result.Failure("Opening failed")
        val session = env.registry.getOrCreate("example")
        runCurrent()

        assertEquals(Result.Failure("Enter a message."), session.submitPrompt("   "))
        assertEquals(ChatSessionState.OpenFailed("Opening failed"), session.state.value)
    }

    @Test
    fun submitPromptPublishesBlankAndRpcFailuresAndClearsOnRunningPrompt() = runTest {
        val env = environment(this)
        val initial = PiSessionState("session")
        env.sessions.value = PiSessionsState(sessionsByDirectory = mapOf(directory to initial))
        val session = env.registry.getOrCreate("example")

        assertEquals(Result.Failure("Enter a message."), session.submitPrompt("   "))
        assertEquals("Enter a message.", (session.state.value as ChatSessionState.Ready).commandError)

        coEvery { env.piSessionStore.startPrompt(directory, "Hello") } returns Result.Failure("Send failed")
        assertEquals(Result.Failure("Send failed"), session.submitPrompt("Hello"))
        assertEquals("Send failed", (session.state.value as ChatSessionState.Ready).commandError)

        val message = PiMessage(PiMessageRole.Assistant, listOf(PiMessagePart.Text("Earlier")))
        env.sessions.value = PiSessionsState(
            sessionsByDirectory = mapOf(directory to initial.copy(messages = listOf(message))),
        )
        runCurrent()
        assertEquals("Send failed", (session.state.value as ChatSessionState.Ready).commandError)

        coEvery { env.piSessionStore.startPrompt(directory, "Hello") } coAnswers {
            env.sessions.value = PiSessionsState(
                sessionsByDirectory = mapOf(
                    directory to initial.copy(isBusy = true, prompt = PiPromptState.Running("p1")),
                ),
            )
            Result.Success("p1")
        }
        assertEquals(Result.Success("p1"), session.submitPrompt("Hello"))
        runCurrent()
        assertNull((session.state.value as ChatSessionState.Ready).commandError)

        env.sessions.value = PiSessionsState(
            sessionsByDirectory = mapOf(
                directory to initial.copy(isBusy = false, prompt = PiPromptState.Finished("p1")),
            ),
        )
        runCurrent()
        coEvery { env.piSessionStore.startPrompt(directory, "Again") } returns Result.Failure("Send failed")
        assertEquals(Result.Failure("Send failed"), session.submitPrompt("Again"))
        assertEquals("Send failed", (session.state.value as ChatSessionState.Ready).commandError)

        env.sessions.value = PiSessionsState(
            sessionsByDirectory = mapOf(
                directory to initial.copy(isBusy = false, prompt = PiPromptState.Finished("p2")),
            ),
        )
        runCurrent()
        assertNull((session.state.value as ChatSessionState.Ready).commandError)
    }

    @Test
    fun submitPromptSurvivesCallerCancellationAndTimesOutInOwnerScope() = runTest {
        val env = environment(this)
        val release = MutableStateFlow(false)
        env.sessions.value = PiSessionsState(sessionsByDirectory = mapOf(directory to PiSessionState("session")))
        coEvery { env.piSessionStore.startPrompt(directory, "Hello") } coAnswers {
            release.first { it }
            Result.Failure("Send failed")
        }
        val session = env.registry.getOrCreate("example")

        val caller = launch { session.submitPrompt("Hello") }
        runCurrent()
        caller.cancelAndJoin()

        release.value = true
        runCurrent()
        assertEquals("Send failed", (session.state.value as ChatSessionState.Ready).commandError)

        val never = MutableStateFlow(false)
        coEvery { env.piSessionStore.startPrompt(directory, "Stall") } coAnswers {
            never.first { it }
            Result.Success("never")
        }
        var timeoutResult: Result<String, String>? = null
        val stalled = launch { timeoutResult = session.submitPrompt("Stall") }
        runCurrent()
        advanceTimeBy(16_000)
        stalled.join()
        assertEquals(Result.Failure("Pi did not reply in time."), timeoutResult)
        assertEquals("Pi did not reply in time.", (session.state.value as ChatSessionState.Ready).commandError)
    }

    @Test
    fun stopPromptPublishesErrorRejectsLateFailureWhenStoppingAndSurvivesCancellation() = runTest {
        val env = environment(this)
        val release = MutableStateFlow(false)
        val running = PiSessionState("session", isBusy = true, prompt = PiPromptState.Running("p1"))
        env.sessions.value = PiSessionsState(sessionsByDirectory = mapOf(directory to running))
        coEvery { env.piSessionStore.cancelPrompt(directory, "p1") } returns Result.Failure("Stop failed")
        val session = env.registry.getOrCreate("example")

        assertEquals(Result.Failure("Stop failed"), session.stopPrompt("p1"))
        assertEquals("Stop failed", (session.state.value as ChatSessionState.Ready).commandError)

        coEvery { env.piSessionStore.cancelPrompt(directory, "p1") } coAnswers {
            release.first { it }
            Result.Failure("Late stop failed")
        }
        val caller = launch { session.stopPrompt("p1") }
        runCurrent()
        caller.cancelAndJoin()
        env.sessions.value = PiSessionsState(
            sessionsByDirectory = mapOf(directory to running.copy(prompt = PiPromptState.Stopping("p1"))),
        )
        runCurrent()
        release.value = true
        runCurrent()
        assertNull((session.state.value as ChatSessionState.Ready).commandError)
    }

    private fun environment(scope: TestScope): Environment {
        val sessions = MutableStateFlow(PiSessionsState())
        val storage = mockk<ProjectStorage>()
        val piSessionStore = mockk<PiSessionStore>()
        val io = StandardTestDispatcher(scope.testScheduler)
        val dispatchers = mockk<AppDispatchers>()
        every { dispatchers.io } returns io
        every { piSessionStore.state } returns sessions
        coEvery { storage.ensureChatWorkingDirectory("example") } returns Result.Success(directory)
        coEvery { piSessionStore.openSession(directory) } coAnswers {
            val current = sessions.value
            current.connectionError?.let { return@coAnswers Result.Failure(it) }
            val session = current.sessionsByDirectory[directory] ?: PiSessionState("session").also {
                sessions.value = current.copy(sessionsByDirectory = current.sessionsByDirectory + (directory to it))
            }
            Result.Success(session)
        }
        return Environment(
            sessions = sessions,
            storage = storage,
            piSessionStore = piSessionStore,
            registry = ChatSessionRegistry(storage, piSessionStore, dispatchers),
        )
    }

    private class Environment(
        val sessions: MutableStateFlow<PiSessionsState>,
        val storage: ProjectStorage,
        val piSessionStore: PiSessionStore,
        val registry: ChatSessionRegistry,
    )
}
