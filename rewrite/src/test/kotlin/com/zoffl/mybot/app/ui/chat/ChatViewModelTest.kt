package com.zoffl.mybot.app.ui.chat

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.app.gateway.PiGateway
import com.zoffl.mybot.app.gateway.PiMessage
import com.zoffl.mybot.app.gateway.PiMessageContent
import com.zoffl.mybot.app.gateway.PiPromptState
import com.zoffl.mybot.app.gateway.PiSessionState
import com.zoffl.mybot.app.gateway.PiSessionsState
import com.zoffl.mybot.app.gateway.ProjectStorage
import com.zoffl.mybot.app.util.Result
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModelTest {
    private val directory = "/projects/example/chat"
    private val sessions = MutableStateFlow(PiSessionsState())
    private val storage = mockk<ProjectStorage>()
    private val pi = mockk<PiGateway>()
    private lateinit var model: ChatViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(StandardTestDispatcher())
        every { pi.state } returns sessions
        coEvery { storage.openChatDirectory("example") } returns Result.Success(directory)
        coEvery { pi.openSession(directory) } coAnswers {
            val session = PiSessionState("session")
            sessions.value = PiSessionsState(byDirectory = mapOf(directory to session))
            Result.Success(session)
        }
    }

    @After
    fun tearDown() {
        if (::model.isInitialized) model.viewModelScope.cancel()
        Dispatchers.resetMain()
    }

    @Test
    fun loadedChatIsImmediatelyReadyWithoutOpening() = runTest {
        val message = PiMessage("assistant", listOf(PiMessageContent("text", "Existing reply")))
        val session = PiSessionState("session", messages = listOf(message))
        sessions.value = PiSessionsState(byDirectory = mapOf(directory to session))

        model = ChatViewModel(storage, pi, SavedStateHandle(mapOf(CHAT_PROJECT to "example")))

        assertEquals(ChatState.Ready(directory, listOf(message), null, false, null, null, null), model.state.value)
        runCurrent()
        coVerify(exactly = 0) { storage.openChatDirectory(any()) }
        coVerify(exactly = 0) { pi.openSession(any()) }
    }

    @Test
    fun waitsForOpeningThenProjectsTheLatestSessionAndLaterUpdates() = runTest {
        val opened = MutableStateFlow(false)
        coEvery { pi.openSession(directory) } coAnswers {
            opened.first { it }
            Result.Success(PiSessionState("session"))
        }
        model = ChatViewModel(storage, pi, SavedStateHandle(mapOf(CHAT_PROJECT to "example")))
        assertEquals(ChatState.Loading, model.state.value)
        runCurrent()
        assertEquals(ChatState.Loading, model.state.value)

        val userMessage = PiMessage("user", listOf(PiMessageContent("text", "Hello")))
        val systemMessage = PiMessage("system", listOf(PiMessageContent("text", "Hidden")))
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
            ChatState.Ready(directory, listOf(userMessage), null, true, running.prompt, null, null),
            model.state.value,
        )

        val partial = PiMessage("assistant", listOf(PiMessageContent("text", "Reply")))
        sessions.value = PiSessionsState(
            byDirectory = mapOf(directory to running.copy(partial = partial)),
            error = "Connection closed",
        )
        runCurrent()
        assertEquals(
            ChatState.Ready(directory, listOf(userMessage), partial, true, running.prompt, "Connection closed", null),
            model.state.value,
        )
    }

    @Test
    fun openingFailureRemainsUnavailableWhenSessionStateChanges() = runTest {
        coEvery { pi.openSession(directory) } returns Result.Failure("Opening failed")
        model = ChatViewModel(storage, pi, SavedStateHandle(mapOf(CHAT_PROJECT to "example")))
        runCurrent()
        assertEquals(ChatState.Unavailable("Opening failed"), model.state.value)

        sessions.value = PiSessionsState(error = "Connection closed")
        runCurrent()
        assertEquals(ChatState.Unavailable("Opening failed"), model.state.value)

        sessions.value = PiSessionsState(byDirectory = mapOf(directory to PiSessionState("late")))
        runCurrent()
        assertEquals(ChatState.Unavailable("Opening failed"), model.state.value)
    }

    @Test
    fun missingProjectDoesNotOpenStorageOrPi() = runTest {
        model = ChatViewModel(storage, pi, SavedStateHandle())
        assertEquals(ChatState.Unavailable("Project is missing."), model.state.value)
        sessions.value = PiSessionsState(byDirectory = mapOf(directory to PiSessionState("session")))
        runCurrent()
        assertEquals(ChatState.Unavailable("Project is missing."), model.state.value)
        coVerify(exactly = 0) { storage.openChatDirectory(any()) }
        coVerify(exactly = 0) { pi.openSession(any()) }
    }

    @Test
    fun sendErrorSurvivesSessionUpdatesAndClearsOnTheNextSend() = runTest {
        coEvery { pi.prompt(directory, "Hello") } returns Result.Failure("Send failed")
        model = ChatViewModel(storage, pi, SavedStateHandle(mapOf(CHAT_PROJECT to "example")))
        runCurrent()

        assertEquals(Result.Failure("Send failed"), model.send(directory, "Hello"))
        runCurrent()
        assertEquals(ChatCommandError("Send failed", null), (model.state.value as ChatState.Ready).commandError)

        val message = PiMessage("assistant", listOf(PiMessageContent("text", "Earlier reply")))
        sessions.value = PiSessionsState(
            byDirectory = mapOf(directory to PiSessionState("session", messages = listOf(message))),
        )
        runCurrent()
        val current = model.state.value as ChatState.Ready
        assertEquals(listOf(message), current.messages)
        assertEquals(ChatCommandError("Send failed", null), current.commandError)

        coEvery { pi.prompt(directory, "Hello") } returns Result.Success("prompt")
        assertEquals(Result.Success("prompt"), model.send(directory, "Hello"))
        runCurrent()
        assertNull((model.state.value as ChatState.Ready).commandError)
    }

    @Test
    fun sendPublishesItsErrorBeforeReturning() = runTest {
        coEvery { pi.prompt(directory, "Hello") } returns Result.Failure("Send failed")
        model = ChatViewModel(storage, pi, SavedStateHandle(mapOf(CHAT_PROJECT to "example")))
        runCurrent()

        assertEquals(Result.Failure("Send failed"), model.send(directory, "Hello"))
        assertEquals(ChatCommandError("Send failed", null), (model.state.value as ChatState.Ready).commandError)
    }

    @Test
    fun stopPublishesItsErrorBeforeReturning() = runTest {
        val running = PiSessionState("session", busy = true, prompt = PiPromptState.Running("prompt"))
        sessions.value = PiSessionsState(byDirectory = mapOf(directory to running))
        coEvery { pi.cancelPrompt(directory, "prompt") } returns Result.Failure("Stop failed")
        model = ChatViewModel(storage, pi, SavedStateHandle(mapOf(CHAT_PROJECT to "example")))
        runCurrent()

        model.stopPrompt(directory, "prompt")
        assertEquals(ChatCommandError("Stop failed", "prompt"), (model.state.value as ChatState.Ready).commandError)
    }

    @Test
    fun cancellationErrorDisappearsWhenItsPromptFinishes() = runTest {
        val running = PiSessionState("session", busy = true, prompt = PiPromptState.Running("prompt"))
        sessions.value = PiSessionsState(byDirectory = mapOf(directory to running))
        coEvery { pi.cancelPrompt(directory, "prompt") } returns Result.Failure("Stop failed")
        model = ChatViewModel(storage, pi, SavedStateHandle(mapOf(CHAT_PROJECT to "example")))
        runCurrent()

        model.stopPrompt(directory, "prompt")
        runCurrent()
        assertEquals(
            ChatCommandError("Stop failed", "prompt"),
            (model.state.value as ChatState.Ready).commandError,
        )

        val finished = running.copy(busy = false, prompt = PiPromptState.Finished("prompt"))
        sessions.value = PiSessionsState(byDirectory = mapOf(directory to finished))
        runCurrent()
        assertNull((model.state.value as ChatState.Ready).commandError)
    }

    @Test
    fun lateCancellationFailureDoesNotAffectTheReplacementPrompt() = runTest {
        val replied = MutableStateFlow(false)
        val running = PiSessionState("session", busy = true, prompt = PiPromptState.Running("old"))
        sessions.value = PiSessionsState(byDirectory = mapOf(directory to running))
        coEvery { pi.cancelPrompt(directory, "old") } coAnswers {
            replied.first { it }
            Result.Failure("Stop failed")
        }
        model = ChatViewModel(storage, pi, SavedStateHandle(mapOf(CHAT_PROJECT to "example")))
        runCurrent()
        launch { model.stopPrompt(directory, "old") }
        runCurrent()

        val replacement = running.copy(prompt = PiPromptState.Running("new"))
        sessions.value = PiSessionsState(byDirectory = mapOf(directory to replacement))
        replied.value = true
        runCurrent()

        val current = model.state.value as ChatState.Ready
        assertEquals(PiPromptState.Running("new"), current.prompt)
        assertNull(current.commandError)
    }
}
