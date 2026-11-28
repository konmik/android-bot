package com.zoffl.mybot.app.ui.chat

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.app.gateway.ChatSessionRegistry
import com.zoffl.mybot.app.gateway.PiGateway
import com.zoffl.mybot.app.gateway.PiMessage
import com.zoffl.mybot.app.gateway.PiMessagePart
import com.zoffl.mybot.app.gateway.PiMessageRole
import com.zoffl.mybot.app.gateway.PiPromptState
import com.zoffl.mybot.app.gateway.PiSessionState
import com.zoffl.mybot.app.gateway.PiSessionsState
import com.zoffl.mybot.app.gateway.ProjectStorage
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
    private val pi = mockk<PiGateway>()
    private val dispatchers = mockk<AppDispatchers>()
    private lateinit var registry: ChatSessionRegistry
    private lateinit var model: ChatViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        every { dispatchers.io } returns dispatcher
        every { pi.state } returns sessions
        coEvery { storage.openChatDirectory("example") } returns Result.Success(directory)
        coEvery { pi.openSession(directory) } coAnswers {
            val session = PiSessionState("session")
            sessions.value = PiSessionsState(byDirectory = mapOf(directory to session))
            Result.Success(session)
        }
        registry = ChatSessionRegistry(storage, pi, dispatchers)
    }

    @After
    fun tearDown() {
        if (::model.isInitialized) model.viewModelScope.cancel()
        Dispatchers.resetMain()
    }

    @Test
    fun loadedChatIsImmediatelyReadyWithoutOpening() = runViewModelTest {
        val message = PiMessage(PiMessageRole.Assistant, listOf(PiMessagePart.Text("Existing reply")))
        val session = PiSessionState("session", messages = listOf(message))
        sessions.value = PiSessionsState(byDirectory = mapOf(directory to session))

        model = ChatViewModel(registry, SavedStateHandle(mapOf(CHAT_PROJECT to "example")))

        assertEquals(
            ChatState.Ready(
                project = "example",
                transcript = ChatTranscriptState.Messages(
                    items = listOf(
                        ChatMessageItem(
                            author = ChatMessageAuthor.Assistant,
                            parts = listOf(ChatMessagePart.Text("Existing reply")),
                            errorMessage = null,
                        ),
                    ),
                    partial = null,
                ),
                errorBanner = null,
                composer = ChatComposerState(canSend = true, runningPromptId = null),
                draftOutcome = ChatDraftOutcome.Active,
            ),
            model.state.value,
        )
        runCurrent()
        coVerify(exactly = 0) { storage.openChatDirectory(any()) }
        coVerify(exactly = 0) { pi.openSession(any()) }
    }

    @Test
    fun waitsForOpeningThenProjectsTheLatestSessionAndLaterUpdates() = runViewModelTest {
        val opened = MutableStateFlow(false)
        coEvery { pi.openSession(directory) } coAnswers {
            opened.first { it }
            Result.Success(PiSessionState("session"))
        }
        model = ChatViewModel(registry, SavedStateHandle(mapOf(CHAT_PROJECT to "example")))
        assertEquals(ChatState.Loading, model.state.value)
        runCurrent()
        assertEquals(ChatState.Loading, model.state.value)

        val userMessage = PiMessage(PiMessageRole.User, listOf(PiMessagePart.Text("Hello")))
        val systemMessage = PiMessage(PiMessageRole.System, listOf(PiMessagePart.Text("Hidden")))
        val running = PiSessionState(
            "session",
            messages = listOf(systemMessage, userMessage),
            busy = true,
            prompt = PiPromptState.Running("prompt"),
        )
        sessions.value = PiSessionsState(byDirectory = mapOf(directory to running))
        opened.value = true
        runCurrent()
        assertEquals(
            ChatState.Ready(
                project = "example",
                transcript = ChatTranscriptState.Messages(
                    items = listOf(
                        ChatMessageItem(
                            author = ChatMessageAuthor.User,
                            parts = listOf(ChatMessagePart.Text("Hello")),
                            errorMessage = null,
                        ),
                    ),
                    partial = null,
                ),
                errorBanner = null,
                composer = ChatComposerState(canSend = false, runningPromptId = "prompt"),
                draftOutcome = ChatDraftOutcome.Active,
            ),
            model.state.value,
        )

        val partial = PiMessage(PiMessageRole.Assistant, listOf(PiMessagePart.Text("Reply")))
        sessions.value = PiSessionsState(
            byDirectory = mapOf(directory to running.copy(partial = partial)),
            error = "Connection closed",
        )
        runCurrent()
        assertEquals(
            ChatState.Ready(
                project = "example",
                transcript = ChatTranscriptState.Messages(
                    items = listOf(
                        ChatMessageItem(
                            author = ChatMessageAuthor.User,
                            parts = listOf(ChatMessagePart.Text("Hello")),
                            errorMessage = null,
                        ),
                    ),
                    partial = ChatMessageItem(
                        author = ChatMessageAuthor.Assistant,
                        parts = listOf(ChatMessagePart.Text("Reply")),
                        errorMessage = null,
                    ),
                ),
                errorBanner = "Connection closed",
                composer = ChatComposerState(canSend = false, runningPromptId = null),
                draftOutcome = ChatDraftOutcome.Disconnected,
            ),
            model.state.value,
        )
    }

    @Test
    fun openingFailureSurvivesUnrelatedUpdatesAndYieldsToGatewayErrorOrLoadedSession() = runViewModelTest {
        coEvery { pi.openSession(directory) } returns Result.Failure("Opening failed")
        model = ChatViewModel(registry, SavedStateHandle(mapOf(CHAT_PROJECT to "example")))
        runCurrent()
        assertEquals(ChatState.Unavailable("Opening failed"), model.state.value)

        sessions.value = PiSessionsState(byDirectory = mapOf("/projects/other/chat" to PiSessionState("other")))
        runCurrent()
        assertEquals(ChatState.Unavailable("Opening failed"), model.state.value)

        sessions.value = PiSessionsState(error = "Connection closed")
        runCurrent()
        assertEquals(ChatState.Unavailable("Connection closed"), model.state.value)

        sessions.value = PiSessionsState(byDirectory = mapOf(directory to PiSessionState("late")))
        runCurrent()
        assertEquals(ChatTranscriptState.Empty, (model.state.value as ChatState.Ready).transcript)
    }

    @Test
    fun gatewayErrorBeforeLoadIsNotLatchedWhenSessionLaterLoads() = runViewModelTest {
        sessions.value = PiSessionsState(error = "Transient host error")
        model = ChatViewModel(registry, SavedStateHandle(mapOf(CHAT_PROJECT to "example")))
        assertEquals(ChatState.Unavailable("Transient host error"), model.state.value)
        runCurrent()
        coVerify(exactly = 0) { storage.openChatDirectory(any()) }
        coVerify(exactly = 0) { pi.openSession(any()) }

        sessions.value = PiSessionsState(byDirectory = mapOf(directory to PiSessionState("session")))
        runCurrent()
        val ready = model.state.value as ChatState.Ready
        assertEquals(ChatTranscriptState.Empty, ready.transcript)
        assertNull(ready.errorBanner)
        assertTrue(ready.composer.canSend)
    }

    @Test
    fun missingOrMismatchedProjectRejectsCommandsAndDoesNotOpen() = runViewModelTest {
        model = ChatViewModel(registry, SavedStateHandle())
        assertEquals(ChatState.Unavailable("Project is missing."), model.state.value)
        assertEquals(Result.Failure("Project is missing."), model.submitPrompt("example", "Hello"))
        assertEquals(Result.Failure("Project is missing."), model.requestStopPrompt("example", "p1"))
        sessions.value = PiSessionsState(byDirectory = mapOf(directory to PiSessionState("session")))
        runCurrent()
        assertEquals(ChatState.Unavailable("Project is missing."), model.state.value)
        coVerify(exactly = 0) { storage.openChatDirectory(any()) }
        coVerify(exactly = 0) { pi.openSession(any()) }
    }

    @Test
    fun sendErrorSurvivesSessionUpdatesAndClearsOnTheNextSend() = runViewModelTest {
        coEvery { pi.prompt(directory, "Hello") } returns Result.Failure("Send failed")
        model = ChatViewModel(registry, SavedStateHandle(mapOf(CHAT_PROJECT to "example")))
        runCurrent()

        assertEquals(Result.Failure("Send failed"), model.submitPrompt("example", "Hello"))
        assertEquals("Send failed", (model.state.value as ChatState.Ready).errorBanner)

        val message = PiMessage(PiMessageRole.Assistant, listOf(PiMessagePart.Text("Earlier reply")))
        sessions.value = PiSessionsState(
            byDirectory = mapOf(directory to PiSessionState("session", messages = listOf(message))),
        )
        runCurrent()
        val current = model.state.value as ChatState.Ready
        assertEquals(
            ChatTranscriptState.Messages(
                items = listOf(
                    ChatMessageItem(ChatMessageAuthor.Assistant, listOf(ChatMessagePart.Text("Earlier reply")), null),
                ),
                partial = null,
            ),
            current.transcript,
        )
        assertEquals("Send failed", current.errorBanner)

        coEvery { pi.prompt(directory, "Hello") } returns Result.Success("prompt")
        assertEquals(Result.Success("prompt"), model.submitPrompt("example", "Hello"))
        val accepted = model.state.value as ChatState.Ready
        assertNull(accepted.errorBanner)
        assertFalse(accepted.composer.canSend)
    }

    @Test
    fun blankPromptPublishesErrorBanner() = runViewModelTest {
        model = ChatViewModel(registry, SavedStateHandle(mapOf(CHAT_PROJECT to "example")))
        runCurrent()

        assertEquals(Result.Failure("Enter a message."), model.submitPrompt("example", "   "))
        runCurrent()
        assertEquals("Enter a message.", (model.state.value as ChatState.Ready).errorBanner)
    }

    @Test
    fun stopPublishesErrorBeforeReturningAndClearsWhenStoppingOrFinished() = runViewModelTest {
        val running = PiSessionState("session", busy = true, prompt = PiPromptState.Running("prompt"))
        sessions.value = PiSessionsState(byDirectory = mapOf(directory to running))
        coEvery { pi.cancelPrompt(directory, "prompt") } returns Result.Failure("Stop failed")
        model = ChatViewModel(registry, SavedStateHandle(mapOf(CHAT_PROJECT to "example")))
        runCurrent()

        assertEquals(Result.Failure("Stop failed"), model.requestStopPrompt("example", "prompt"))
        assertEquals("Stop failed", (model.state.value as ChatState.Ready).errorBanner)

        sessions.value = PiSessionsState(
            byDirectory = mapOf(directory to running.copy(prompt = PiPromptState.Stopping("prompt"))),
        )
        runCurrent()
        assertNull((model.state.value as ChatState.Ready).errorBanner)

        val finished = running.copy(busy = false, prompt = PiPromptState.Finished("prompt"))
        sessions.value = PiSessionsState(byDirectory = mapOf(directory to finished))
        runCurrent()
        assertNull((model.state.value as ChatState.Ready).errorBanner)
    }

    @Test
    fun lateCancellationFailureDoesNotAffectTheReplacementPrompt() = runViewModelTest {
        val replied = MutableStateFlow(false)
        val running = PiSessionState("session", busy = true, prompt = PiPromptState.Running("old"))
        sessions.value = PiSessionsState(byDirectory = mapOf(directory to running))
        coEvery { pi.cancelPrompt(directory, "old") } coAnswers {
            replied.first { it }
            Result.Failure("Stop failed")
        }
        model = ChatViewModel(registry, SavedStateHandle(mapOf(CHAT_PROJECT to "example")))
        runCurrent()
        launch { model.requestStopPrompt("example", "old") }
        runCurrent()

        val replacement = running.copy(prompt = PiPromptState.Running("new"))
        sessions.value = PiSessionsState(byDirectory = mapOf(directory to replacement))
        replied.value = true
        runCurrent()

        val current = model.state.value as ChatState.Ready
        assertEquals("new", current.composer.runningPromptId)
        assertNull(current.errorBanner)
    }

    @Test
    fun callerCancellationDuringSubmitStillPublishesCommandError() = runViewModelTest {
        val release = MutableStateFlow(false)
        coEvery { pi.prompt(directory, "Hello") } coAnswers {
            release.first { it }
            Result.Failure("Send failed")
        }
        model = ChatViewModel(registry, SavedStateHandle(mapOf(CHAT_PROJECT to "example")))
        runCurrent()

        val caller = launch { model.submitPrompt("example", "Hello") }
        runCurrent()
        assertFalse((model.state.value as ChatState.Ready).composer.canSend)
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
        sessions.value = PiSessionsState(byDirectory = mapOf(directory to finished))
        model = ChatViewModel(registry, SavedStateHandle(mapOf(CHAT_PROJECT to "example")))
        runCurrent()

        val ready = model.state.value as ChatState.Ready
        assertNull(ready.errorBanner)
        assertEquals(ChatDraftOutcome.Finished("prompt", failed = true), ready.draftOutcome)
    }

    private fun runViewModelTest(block: suspend TestScope.() -> Unit) = runTest(dispatcher) { block() }
}
