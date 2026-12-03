package com.zoffl.mybot.app.ui.chat

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.app.gateway.pi.PiGateway
import com.zoffl.mybot.app.gateway.pi.PiMessage
import com.zoffl.mybot.app.gateway.pi.PiMessagePart
import com.zoffl.mybot.app.gateway.pi.PiMessageRole
import com.zoffl.mybot.app.gateway.pi.PiPromptState
import com.zoffl.mybot.app.gateway.pi.PiSessionEvent
import com.zoffl.mybot.app.gateway.pi.PiSessionState
import com.zoffl.mybot.app.stateful.ChatSessionRepository
import com.zoffl.mybot.app.util.AppDispatchers
import com.zoffl.mybot.app.util.Result
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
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
    private val directory = "/projects/example"
    private val dispatcher = StandardTestDispatcher()
    private val events = MutableStateFlow<PiSessionEvent?>(null)
    private val gateway = mockk<PiGateway>()
    private val dispatchers = mockk<AppDispatchers>()
    private var openCount = 0
    private var activeObservers = 0
    private lateinit var repository: ChatSessionRepository
    private lateinit var model: ChatViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        openCount = 0
        activeObservers = 0
        every { dispatchers.io } returns dispatcher
        every { gateway.observeSession(directory) } returns events
            .filterNotNull()
            .onStart {
                openCount += 1
                activeObservers += 1
            }
            .onCompletion {
                activeObservers -= 1
            }
        repository = ChatSessionRepository(gateway, dispatchers)
    }

    @After
    fun tearDown() {
        if (::model.isInitialized) model.viewModelScope.cancel()
        Dispatchers.resetMain()
    }

    @Test
    fun reopeningChatWithinOneMinuteImmediatelySeesReadyWithoutReopeningSession() = runViewModelTest {
        val message = PiMessage(PiMessageRole.Assistant, listOf(PiMessagePart.Text("Existing reply")))
        events.value = PiSessionEvent.Ready(PiSessionState("session", messages = listOf(message)))
        val first = ChatViewModel(repository, SavedStateHandle(mapOf(CHAT_PROJECT_KEY to "example")))
        runCurrent()
        assertEquals(1, openCount)
        assertEquals(1, activeObservers)
        val expected = ChatState.Ready(
            transcript = ChatTranscriptState.Messages(items = listOf(message)),
            errorBanner = null,
            composer = ChatComposerState(
                canSend = true,
                runningPromptId = null,
                canStop = false,
                promptOutcome = ChatPromptOutcome.Pending,
            ),
        )
        assertEquals(expected, first.state.value)

        first.viewModelScope.cancel()
        runCurrent()
        advanceTimeBy(59_000)
        runCurrent()
        assertEquals(1, openCount)
        assertEquals(1, activeObservers)

        model = ChatViewModel(repository, SavedStateHandle(mapOf(CHAT_PROJECT_KEY to "example")))
        assertEquals(expected, model.state.value)
        runCurrent()
        advanceTimeBy(120_000)
        runCurrent()
        assertEquals(1, openCount)
        assertEquals(1, activeObservers)
        assertEquals(expected, model.state.value)
    }

    @Test
    fun reopeningChatAfterOneMinuteOpensFreshSession() = runViewModelTest {
        val message = PiMessage(PiMessageRole.Assistant, listOf(PiMessagePart.Text("First reply")))
        events.value = PiSessionEvent.Ready(PiSessionState("first", messages = listOf(message)))
        val first = ChatViewModel(repository, SavedStateHandle(mapOf(CHAT_PROJECT_KEY to "example")))
        runCurrent()
        assertEquals(1, openCount)
        assertEquals(1, activeObservers)

        first.viewModelScope.cancel()
        runCurrent()
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(0, activeObservers)

        events.value = null
        model = ChatViewModel(repository, SavedStateHandle(mapOf(CHAT_PROJECT_KEY to "example")))
        assertEquals(ChatState.Loading, model.state.value)
        runCurrent()
        assertEquals(2, openCount)
        assertEquals(1, activeObservers)

        val secondMessage = PiMessage(PiMessageRole.Assistant, listOf(PiMessagePart.Text("Fresh reply")))
        events.value = PiSessionEvent.Ready(PiSessionState("second", messages = listOf(secondMessage)))
        runCurrent()
        assertEquals(
            ChatTranscriptState.Messages(items = listOf(secondMessage)),
            (model.state.value as ChatState.Ready).transcript,
        )
    }

    @Test
    fun waitsForOpeningThenProjectsTheLatestSessionAndLaterUpdates() = runViewModelTest {
        model = ChatViewModel(repository, SavedStateHandle(mapOf(CHAT_PROJECT_KEY to "example")))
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
        events.value = PiSessionEvent.Ready(running)
        runCurrent()
        assertEquals(
            ChatState.Ready(
                transcript = ChatTranscriptState.Messages(items = listOf(userMessage)),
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

        val reply = PiMessage(PiMessageRole.Assistant, listOf(PiMessagePart.Text("Reply")))
        events.value = PiSessionEvent.Disconnected(
            error = "Connection closed",
            session = running.copy(messages = running.messages + reply),
        )
        runCurrent()
        assertEquals(
            ChatState.Ready(
                transcript = ChatTranscriptState.Messages(items = listOf(userMessage, reply)),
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
    fun openingFailureYieldsToDisconnectedOrLoadedSession() = runViewModelTest {
        events.value = PiSessionEvent.OpenFailed("Opening failed")
        model = ChatViewModel(repository, SavedStateHandle(mapOf(CHAT_PROJECT_KEY to "example")))
        runCurrent()
        assertEquals(ChatState.Unavailable("Opening failed"), model.state.value)

        events.value = PiSessionEvent.Disconnected("Connection closed")
        runCurrent()
        assertEquals(ChatState.Unavailable("Connection closed"), model.state.value)

        events.value = PiSessionEvent.Ready(PiSessionState("late"))
        runCurrent()
        assertEquals(ChatTranscriptState.Empty, (model.state.value as ChatState.Ready).transcript)
    }

    @Test
    fun secondViewModelStaysLoadingWhileSessionIsAlreadyOpening() = runViewModelTest {
        val first = ChatViewModel(repository, SavedStateHandle(mapOf(CHAT_PROJECT_KEY to "example")))
        runCurrent()
        model = ChatViewModel(repository, SavedStateHandle(mapOf(CHAT_PROJECT_KEY to "example")))
        runCurrent()
        assertEquals(ChatState.Loading, model.state.value)
        assertEquals(1, openCount)
        assertEquals(1, activeObservers)

        events.value = PiSessionEvent.Ready(PiSessionState("session"))
        runCurrent()
        assertEquals(ChatTranscriptState.Empty, (model.state.value as ChatState.Ready).transcript)
        first.viewModelScope.cancel()
    }

    @Test
    fun gatewayErrorBeforeLoadIsNotLatchedWhenSessionLaterLoads() = runViewModelTest {
        events.value = PiSessionEvent.Disconnected("Transient host error")
        model = ChatViewModel(repository, SavedStateHandle(mapOf(CHAT_PROJECT_KEY to "example")))
        runCurrent()
        assertEquals(ChatState.Unavailable("Transient host error"), model.state.value)

        events.value = PiSessionEvent.Ready(PiSessionState("session"))
        runCurrent()
        val ready = model.state.value as ChatState.Ready
        assertEquals(ChatTranscriptState.Empty, ready.transcript)
        assertNull(ready.errorBanner)
        assertTrue(ready.composer.canSend)
    }

    @Test
    fun sendErrorSurvivesSessionUpdatesAndClearsOnTheNextSend() = runViewModelTest {
        events.value = PiSessionEvent.Ready(PiSessionState("session"))
        coEvery { gateway.startPrompt(directory, "Hello") } returns Result.Failure("Send failed")
        model = ChatViewModel(repository, SavedStateHandle(mapOf(CHAT_PROJECT_KEY to "example")))
        runCurrent()

        assertEquals(Result.Failure("Send failed"), model.submitPrompt("Hello"))
        runCurrent()
        assertEquals("Send failed", (model.state.value as ChatState.Ready).errorBanner)

        val message = PiMessage(PiMessageRole.Assistant, listOf(PiMessagePart.Text("Earlier reply")))
        events.value = PiSessionEvent.Ready(PiSessionState("session", messages = listOf(message)))
        runCurrent()
        val current = model.state.value as ChatState.Ready
        assertEquals(
            ChatTranscriptState.Messages(items = listOf(message)),
            current.transcript,
        )
        assertEquals("Send failed", current.errorBanner)

        coEvery { gateway.startPrompt(directory, "Hello") } coAnswers {
            events.value = PiSessionEvent.Ready(
                PiSessionState(
                    "session",
                    messages = listOf(message),
                    isBusy = true,
                    prompt = PiPromptState.Running("prompt"),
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
        events.value = PiSessionEvent.Ready(PiSessionState("session"))
        model = ChatViewModel(repository, SavedStateHandle(mapOf(CHAT_PROJECT_KEY to "example")))
        runCurrent()

        assertEquals(Result.Failure("Enter a message."), model.submitPrompt("   "))
        runCurrent()
        assertEquals("Enter a message.", (model.state.value as ChatState.Ready).errorBanner)
    }

    @Test
    fun stopPublishesErrorAndClearsWhenStoppingOrFinished() = runViewModelTest {
        val running = PiSessionState("session", isBusy = true, prompt = PiPromptState.Running("prompt"))
        events.value = PiSessionEvent.Ready(running)
        coEvery { gateway.cancelPrompt(directory, "prompt") } returns Result.Failure("Stop failed")
        model = ChatViewModel(repository, SavedStateHandle(mapOf(CHAT_PROJECT_KEY to "example")))
        runCurrent()

        assertEquals(Result.Failure("Stop failed"), model.stopPrompt("prompt"))
        runCurrent()
        assertEquals("Stop failed", (model.state.value as ChatState.Ready).errorBanner)

        events.value = PiSessionEvent.Ready(running.copy(prompt = PiPromptState.Stopping("prompt")))
        runCurrent()
        assertNull((model.state.value as ChatState.Ready).errorBanner)

        val finished = running.copy(isBusy = false, prompt = PiPromptState.Finished("prompt"))
        events.value = PiSessionEvent.Ready(finished)
        runCurrent()
        assertNull((model.state.value as ChatState.Ready).errorBanner)
    }

    @Test
    fun lateCancellationFailureDoesNotAffectTheReplacementPrompt() = runViewModelTest {
        val replied = MutableStateFlow(false)
        val running = PiSessionState("session", isBusy = true, prompt = PiPromptState.Running("old"))
        events.value = PiSessionEvent.Ready(running)
        coEvery { gateway.cancelPrompt(directory, "old") } coAnswers {
            replied.first { it }
            Result.Failure("Stop failed")
        }
        model = ChatViewModel(repository, SavedStateHandle(mapOf(CHAT_PROJECT_KEY to "example")))
        runCurrent()
        launch { model.stopPrompt("old") }
        runCurrent()

        val replacement = running.copy(prompt = PiPromptState.Running("new"))
        events.value = PiSessionEvent.Ready(replacement)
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
        events.value = PiSessionEvent.Ready(PiSessionState("session"))
        coEvery { gateway.startPrompt(directory, "Hello") } coAnswers {
            release.first { it }
            Result.Failure("Send failed")
        }
        model = ChatViewModel(repository, SavedStateHandle(mapOf(CHAT_PROJECT_KEY to "example")))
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
        events.value = PiSessionEvent.Ready(finished)
        model = ChatViewModel(repository, SavedStateHandle(mapOf(CHAT_PROJECT_KEY to "example")))
        runCurrent()

        val ready = model.state.value as ChatState.Ready
        assertNull(ready.errorBanner)
        assertEquals(ChatPromptOutcome.Finished("prompt", failed = true), ready.composer.promptOutcome)
    }

    @Test
    fun hidesEmptyMessagesDuringFirstReplyAndShowsNonDuplicatePromptErrorIgnoringSystemMessages() = runViewModelTest {
        val emptyAssistant = PiMessage(PiMessageRole.Assistant, emptyList(), errorMessage = null)
        val trailingSystem = PiMessage(PiMessageRole.System, listOf(PiMessagePart.Text("Info")), errorMessage = "Model failed")
        events.value = PiSessionEvent.Ready(
            PiSessionState(
                "session",
                messages = listOf(emptyAssistant, trailingSystem),
                isBusy = true,
                prompt = PiPromptState.Stopping("p1"),
            ),
        )
        model = ChatViewModel(repository, SavedStateHandle(mapOf(CHAT_PROJECT_KEY to "example")))
        runCurrent()

        val loadingFirst = model.state.value as ChatState.Ready
        assertEquals(ChatTranscriptState.LoadingFirstMessage, loadingFirst.transcript)
        assertEquals(ChatPromptOutcome.Pending, loadingFirst.composer.promptOutcome)

        events.value = PiSessionEvent.Ready(
            PiSessionState(
                "session",
                messages = listOf(emptyAssistant, trailingSystem),
                isBusy = false,
                prompt = PiPromptState.Finished("p1", error = "Model failed"),
            ),
        )
        runCurrent()

        val failedBanner = model.state.value as ChatState.Ready
        assertEquals(ChatTranscriptState.Empty, failedBanner.transcript)
        assertEquals("Model failed", failedBanner.errorBanner)
        assertEquals(ChatPromptOutcome.Finished("p1", failed = true), failedBanner.composer.promptOutcome)

        val failedAssistant = PiMessage(PiMessageRole.Assistant, emptyList(), errorMessage = "Model failed")
        events.value = PiSessionEvent.Ready(
            PiSessionState(
                "session",
                messages = listOf(failedAssistant, trailingSystem),
                isBusy = false,
                prompt = PiPromptState.Finished("p2", error = "Model failed"),
            ),
        )
        runCurrent()

        val deduplicated = model.state.value as ChatState.Ready
        assertNull(deduplicated.errorBanner)
        assertEquals(ChatTranscriptState.Messages(listOf(failedAssistant)), deduplicated.transcript)
    }

    private fun runViewModelTest(block: suspend TestScope.() -> Unit) = runTest(dispatcher) {
        try {
            block()
        } finally {
            if (::model.isInitialized) model.viewModelScope.cancel()
            advanceUntilIdle()
        }
    }
}
