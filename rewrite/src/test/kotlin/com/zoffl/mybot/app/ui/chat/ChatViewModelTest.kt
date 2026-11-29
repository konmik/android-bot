package com.zoffl.mybot.app.ui.chat

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.app.gateway.PiMessage
import com.zoffl.mybot.app.gateway.PiMessagePart
import com.zoffl.mybot.app.gateway.PiMessageRole
import com.zoffl.mybot.app.gateway.PiPromptState
import com.zoffl.mybot.app.gateway.PiSessionState
import com.zoffl.mybot.app.gateway.ProjectStorage
import com.zoffl.mybot.app.stateful.ChatSessionRegistry
import com.zoffl.mybot.app.stateful.PiSessionStore
import com.zoffl.mybot.app.stateful.PiSessionsState
import com.zoffl.mybot.app.util.AppDispatchers
import com.zoffl.mybot.app.util.Result
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModelTest {
    private val directory = "/projects/example/chat"
    private val dispatcher = StandardTestDispatcher()
    private val sessions = MutableStateFlow(PiSessionsState())
    private val storage = mockk<ProjectStorage>()
    private val piSessionStore = mockk<PiSessionStore>()
    private val dispatchers = mockk<AppDispatchers>()
    private lateinit var registry: ChatSessionRegistry
    private lateinit var model: ChatViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        every { dispatchers.io } returns dispatcher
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
        registry = ChatSessionRegistry(storage, piSessionStore, dispatchers)
    }

    @After
    fun tearDown() {
        if (::model.isInitialized) model.viewModelScope.cancel()
        Dispatchers.resetMain()
    }

    @Test
    fun reopenedChatIsImmediatelyReadyWithoutOpeningAgain() = runViewModelTest {
        val message = PiMessage(PiMessageRole.Assistant, listOf(PiMessagePart.Text("Existing reply")))
        val session = PiSessionState("session", messages = listOf(message))
        coEvery { piSessionStore.openSession(directory) } coAnswers {
            sessions.value = PiSessionsState(sessionsByDirectory = mapOf(directory to session))
            Result.Success(session)
        }
        val first = ChatViewModel(registry, SavedStateHandle(mapOf(CHAT_PROJECT_KEY to "example")))
        runCurrent()
        first.viewModelScope.cancel()

        model = ChatViewModel(registry, SavedStateHandle(mapOf(CHAT_PROJECT_KEY to "example")))

        assertEquals(
            ChatState.Ready(
                transcript = ChatTranscriptState.Messages(items = listOf(message), streamingMessage = null),
                errorBanner = null,
                composer = ChatComposerState(
                    canSend = true,
                    runningPromptId = null,
                    canStop = false,
                    promptOutcome = ChatPromptOutcome.Pending,
                ),
            ),
            model.state.value,
        )
        runCurrent()
        coVerify(exactly = 1) { storage.ensureChatWorkingDirectory("example") }
        coVerify(exactly = 1) { piSessionStore.openSession(directory) }
    }

    @Test
    fun waitsForOpeningThenProjectsTheLatestSessionAndLaterUpdates() = runViewModelTest {
        val opened = MutableStateFlow(false)
        coEvery { piSessionStore.openSession(directory) } coAnswers {
            opened.first { it }
            Result.Success(PiSessionState("session"))
        }
        model = ChatViewModel(registry, SavedStateHandle(mapOf(CHAT_PROJECT_KEY to "example")))
        assertEquals(ChatState.Loading, model.state.value)
        runCurrent()
        assertEquals(ChatState.Loading, model.state.value)

        val userMessage = PiMessage(PiMessageRole.User, listOf(PiMessagePart.Text("Hello")))
        val systemMessage = PiMessage(PiMessageRole.System, listOf(PiMessagePart.Text("Hidden")))
        val running = PiSessionState(
            "session",
            messages = listOf(systemMessage, userMessage),
            isBusy = true,
            prompt = PiPromptState.Running("prompt"),
        )
        sessions.value = PiSessionsState(sessionsByDirectory = mapOf(directory to running))
        opened.value = true
        runCurrent()
        assertEquals(
            ChatState.Ready(
                transcript = ChatTranscriptState.Messages(items = listOf(userMessage), streamingMessage = null),
                errorBanner = null,
                composer = ChatComposerState(
                    canSend = false,
                    runningPromptId = "prompt",
                    canStop = true,
                    promptOutcome = ChatPromptOutcome.Pending,
                ),
            ),
            model.state.value,
        )

        val streaming = PiMessage(PiMessageRole.Assistant, listOf(PiMessagePart.Text("Reply")))
        sessions.value = PiSessionsState(
            sessionsByDirectory = mapOf(directory to running.copy(streamingMessage = streaming)),
            connectionError = "Connection closed",
        )
        runCurrent()
        assertEquals(
            ChatState.Ready(
                transcript = ChatTranscriptState.Messages(items = listOf(userMessage), streamingMessage = streaming),
                errorBanner = "Connection closed",
                composer = ChatComposerState(
                    canSend = false,
                    runningPromptId = null,
                    canStop = false,
                    promptOutcome = ChatPromptOutcome.Disconnected,
                ),
            ),
            model.state.value,
        )
    }

    @Test
    fun openingFailureSurvivesUnrelatedUpdatesAndYieldsToGatewayErrorOrLoadedSession() = runViewModelTest {
        coEvery { piSessionStore.openSession(directory) } returns Result.Failure("Opening failed")
        model = ChatViewModel(registry, SavedStateHandle(mapOf(CHAT_PROJECT_KEY to "example")))
        runCurrent()
        assertEquals(ChatState.Unavailable("Opening failed"), model.state.value)

        sessions.value = PiSessionsState(sessionsByDirectory = mapOf("/projects/other/chat" to PiSessionState("other")))
        runCurrent()
        assertEquals(ChatState.Unavailable("Opening failed"), model.state.value)

        sessions.value = PiSessionsState(connectionError = "Connection closed")
        runCurrent()
        assertEquals(ChatState.Unavailable("Connection closed"), model.state.value)

        sessions.value = PiSessionsState(sessionsByDirectory = mapOf(directory to PiSessionState("late")))
        runCurrent()
        assertEquals(ChatTranscriptState.Empty, (model.state.value as ChatState.Ready).transcript)
    }

    @Test
    fun secondViewModelStaysLoadingWhileSessionIsAlreadyOpening() = runViewModelTest {
        val opened = MutableStateFlow(false)
        coEvery { piSessionStore.openSession(directory) } coAnswers {
            opened.first { it }
            val session = PiSessionState("session")
            sessions.value = PiSessionsState(sessionsByDirectory = mapOf(directory to session))
            Result.Success(session)
        }
        val first = ChatViewModel(registry, SavedStateHandle(mapOf(CHAT_PROJECT_KEY to "example")))
        runCurrent()
        model = ChatViewModel(registry, SavedStateHandle(mapOf(CHAT_PROJECT_KEY to "example")))
        runCurrent()
        assertEquals(ChatState.Loading, model.state.value)

        opened.value = true
        runCurrent()
        assertEquals(ChatTranscriptState.Empty, (model.state.value as ChatState.Ready).transcript)
        first.viewModelScope.cancel()
    }

    @Test
    fun gatewayErrorBeforeLoadIsNotLatchedWhenSessionLaterLoads() = runViewModelTest {
        sessions.value = PiSessionsState(connectionError = "Transient host error")
        model = ChatViewModel(registry, SavedStateHandle(mapOf(CHAT_PROJECT_KEY to "example")))
        assertEquals(ChatState.Unavailable("Transient host error"), model.state.value)
        runCurrent()
        assertEquals(ChatState.Unavailable("Transient host error"), model.state.value)

        sessions.value = PiSessionsState(sessionsByDirectory = mapOf(directory to PiSessionState("session")))
        runCurrent()
        val ready = model.state.value as ChatState.Ready
        assertEquals(ChatTranscriptState.Empty, ready.transcript)
        assertNull(ready.errorBanner)
        assertTrue(ready.composer.canSend)
    }

    @Test
    fun sendErrorSurvivesSessionUpdatesAndClearsOnTheNextSend() = runViewModelTest {
        coEvery { piSessionStore.startPrompt(directory, "Hello") } returns Result.Failure("Send failed")
        model = ChatViewModel(registry, SavedStateHandle(mapOf(CHAT_PROJECT_KEY to "example")))
        runCurrent()

        assertEquals(Result.Failure("Send failed"), model.submitPrompt("Hello"))
        runCurrent()
        assertEquals("Send failed", (model.state.value as ChatState.Ready).errorBanner)

        val message = PiMessage(PiMessageRole.Assistant, listOf(PiMessagePart.Text("Earlier reply")))
        sessions.value = PiSessionsState(
            sessionsByDirectory = mapOf(directory to PiSessionState("session", messages = listOf(message))),
        )
        runCurrent()
        val current = model.state.value as ChatState.Ready
        assertEquals(
            ChatTranscriptState.Messages(items = listOf(message), streamingMessage = null),
            current.transcript,
        )
        assertEquals("Send failed", current.errorBanner)

        coEvery { piSessionStore.startPrompt(directory, "Hello") } coAnswers {
            sessions.value = PiSessionsState(
                sessionsByDirectory = mapOf(
                    directory to PiSessionState(
                        "session",
                        messages = listOf(message),
                        isBusy = true,
                        prompt = PiPromptState.Running("prompt"),
                    ),
                ),
            )
            Result.Success("prompt")
        }
        assertEquals(Result.Success("prompt"), model.submitPrompt("Hello"))
        runCurrent()
        val accepted = model.state.value as ChatState.Ready
        assertNull(accepted.errorBanner)
        assertFalse(accepted.composer.canSend)
    }

    @Test
    fun blankPromptPublishesErrorBanner() = runViewModelTest {
        model = ChatViewModel(registry, SavedStateHandle(mapOf(CHAT_PROJECT_KEY to "example")))
        runCurrent()

        assertEquals(Result.Failure("Enter a message."), model.submitPrompt("   "))
        runCurrent()
        assertEquals("Enter a message.", (model.state.value as ChatState.Ready).errorBanner)
    }

    @Test
    fun stopPublishesErrorAndClearsWhenStoppingOrFinished() = runViewModelTest {
        val running = PiSessionState("session", isBusy = true, prompt = PiPromptState.Running("prompt"))
        sessions.value = PiSessionsState(sessionsByDirectory = mapOf(directory to running))
        coEvery { piSessionStore.cancelPrompt(directory, "prompt") } returns Result.Failure("Stop failed")
        model = ChatViewModel(registry, SavedStateHandle(mapOf(CHAT_PROJECT_KEY to "example")))
        runCurrent()

        assertEquals(Result.Failure("Stop failed"), model.stopPrompt("prompt"))
        runCurrent()
        assertEquals("Stop failed", (model.state.value as ChatState.Ready).errorBanner)

        sessions.value = PiSessionsState(
            sessionsByDirectory = mapOf(directory to running.copy(prompt = PiPromptState.Stopping("prompt"))),
        )
        runCurrent()
        assertNull((model.state.value as ChatState.Ready).errorBanner)

        val finished = running.copy(isBusy = false, prompt = PiPromptState.Finished("prompt"))
        sessions.value = PiSessionsState(sessionsByDirectory = mapOf(directory to finished))
        runCurrent()
        assertNull((model.state.value as ChatState.Ready).errorBanner)
    }

    @Test
    fun lateCancellationFailureDoesNotAffectTheReplacementPrompt() = runViewModelTest {
        val replied = MutableStateFlow(false)
        val running = PiSessionState("session", isBusy = true, prompt = PiPromptState.Running("old"))
        sessions.value = PiSessionsState(sessionsByDirectory = mapOf(directory to running))
        coEvery { piSessionStore.cancelPrompt(directory, "old") } coAnswers {
            replied.first { it }
            Result.Failure("Stop failed")
        }
        model = ChatViewModel(registry, SavedStateHandle(mapOf(CHAT_PROJECT_KEY to "example")))
        runCurrent()
        launch { model.stopPrompt("old") }
        runCurrent()

        val replacement = running.copy(prompt = PiPromptState.Running("new"))
        sessions.value = PiSessionsState(sessionsByDirectory = mapOf(directory to replacement))
        replied.value = true
        runCurrent()

        val current = model.state.value as ChatState.Ready
        assertEquals("new", current.composer.runningPromptId)
        assertTrue(current.composer.canStop)
        assertNull(current.errorBanner)
    }

    @Test
    fun callerCancellationDuringSubmitStillPublishesCommandError() = runViewModelTest {
        val release = MutableStateFlow(false)
        coEvery { piSessionStore.startPrompt(directory, "Hello") } coAnswers {
            release.first { it }
            Result.Failure("Send failed")
        }
        model = ChatViewModel(registry, SavedStateHandle(mapOf(CHAT_PROJECT_KEY to "example")))
        runCurrent()

        val caller = launch { model.submitPrompt("Hello") }
        runCurrent()
        caller.cancelAndJoin()

        release.value = true
        runCurrent()
        val ready = model.state.value as ChatState.Ready
        assertEquals("Send failed", ready.errorBanner)
        assertTrue(ready.composer.canSend)
    }

    @Test
    fun errorBannerDeduplicatesMatchingLastMessageError() = runViewModelTest {
        val failedMessage = PiMessage(PiMessageRole.Assistant, emptyList(), errorMessage = "Model failed")
        val finished = PiSessionState(
            "session",
            messages = listOf(failedMessage),
            prompt = PiPromptState.Finished("prompt", error = "Model failed"),
        )
        sessions.value = PiSessionsState(sessionsByDirectory = mapOf(directory to finished))
        model = ChatViewModel(registry, SavedStateHandle(mapOf(CHAT_PROJECT_KEY to "example")))
        runCurrent()

        val ready = model.state.value as ChatState.Ready
        assertNull(ready.errorBanner)
        assertEquals(ChatPromptOutcome.Finished("prompt", failed = true), ready.composer.promptOutcome)
    }

    private fun runViewModelTest(block: suspend TestScope.() -> Unit) = runTest(dispatcher) { block() }
}
