package com.zoffl.android.bot.ui.chat

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import com.zoffl.android.bot.R
import com.zoffl.android.bot.fixtures.mockAppAnalytics
import com.zoffl.android.bot.fixtures.mockCrashReporter
import com.zoffl.android.bot.fixtures.mockVirtualScreenPreview
import com.zoffl.android.bot.stateful.chat.ChatConversationData
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.stateful.projects.ProjectChats
import com.zoffl.android.bot.stateful.projects.ProjectChatsState
import com.zoffl.android.bot.stateful.projects.ProjectSessionState
import com.zoffl.android.bot.stateful.projects.ProjectsState
import com.zoffl.android.bot.stateful.speech.Dictation
import com.zoffl.android.bot.stateful.speech.DictationState
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.UiText
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlin.test.assertIs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import com.zoffl.android.bot.stateful.chat.data

@OptIn(ExperimentalCoroutinesApi::class)
class ChatOpeningTest {
    @Before fun setUp() { Dispatchers.setMain(UnconfinedTestDispatcher()) }
    @After fun tearDown() { Dispatchers.resetMain() }

    private class ProjectsScenario {
        val state = MutableStateFlow(ProjectChatsState(ProjectsState(), chat = ChatState.NotStarted()))
        val selections = mutableListOf<String?>()
        var pending: CompletableDeferred<Unit>? = null
        var selectionFailure: Exception? = null
        val mock = mockk<ProjectChats> {
            every { this@mockk.state } returns this@ProjectsScenario.state
            every { rejectedPrompts } returns emptyFlow()
            every { setChatOpen(any(), any(), any()) } returns Unit
            coEvery { select(any()) } coAnswers {
                val projectFolder = firstArg<String?>()
                selections += projectFolder
                selectionFailure?.let { throw it }
                pending?.await()
                val cwd = projectFolder?.let { "/projects/$it" } ?: "/workspace"
                val chat = ChatState.NotStarted(ChatConversationData(cwd = cwd))
                this@ProjectsScenario.state.value = ProjectChatsState(ProjectsState(), sessions = mapOf(cwd to ProjectSessionState("fixture", cwd, chat)), chat = chat)
                Result.Success(cwd)
            }
        }
    }

    private fun createOpeningModel(projectFolder: String?, sessions: ProjectChats,
        saved: SavedStateHandle = SavedStateHandle()): ChatViewModel {
        return ChatViewModel(saved.apply { set("project-folder", projectFolder) }, sessions, mockk<Dictation>(relaxed = true) {
            every { state } returns MutableStateFlow(DictationState.Idle())
        }, mockk(relaxed = true), mockVirtualScreenPreview(), mockk(relaxed = true), mockAppAnalytics(), mockCrashReporter())
    }

    private fun ChatViewModel.conversation(): ChatUiState.Conversation = assertIs(state.value)

    @Test fun directoryRemainsFixedWhileOpeningAndAfterLaunchArgumentsChange() = runTest {
        val projects = ProjectsScenario().also { it.pending = CompletableDeferred() }
        val saved = SavedStateHandle()
        val model = createOpeningModel("first", projects.mock, saved)
        assertEquals("/projects/first", model.conversation().cwd)
        assertTrue(!model.conversation().composer.inputEnabled)
        saved["project-folder"] = "second"
        saved["cwd"] = "/projects/second"
        projects.pending!!.complete(Unit)
        runCurrent()
        assertEquals("/projects/first", model.conversation().cwd)
        assertTrue(model.conversation().composer.inputEnabled)
        assertEquals(listOf("first"), projects.selections)
    }

    @Test fun generalChatHasItsDirectoryBeforeOpeningCompletes() = runTest {
        val projects = ProjectsScenario().also { it.pending = CompletableDeferred() }
        val model = createOpeningModel(null, projects.mock)
        assertEquals("/workspace", model.conversation().cwd)
        assertFalse(model.conversation().composer.inputEnabled)
        projects.pending!!.complete(Unit)
        runCurrent()
        assertEquals("/workspace", model.conversation().cwd)
        assertEquals(listOf<String?>(null), projects.selections)
    }

    @Test fun conversationBecomesAvailableOnlyAfterSelectionCompletes() = runTest {
        val pending = CompletableDeferred<Unit>()
        val projects = ProjectsScenario().also { it.pending = pending }
        val model = createOpeningModel("project", projects.mock)
        assertEquals("/projects/project", model.conversation().cwd)
        assertFalse(model.conversation().composer.inputEnabled)
        pending.complete(Unit)
        runCurrent()
        assertEquals("/projects/project", model.conversation().cwd)
        assertTrue(model.conversation().composer.inputEnabled)
    }

    @Test fun eachEntryLoadsTheProjectFromItsLaunchArgumentOnce() = runTest {
        val projects = ProjectsScenario()
        val first = createOpeningModel("first", projects.mock)
        val second = createOpeningModel("second", projects.mock)
        assertEquals("/projects/first", first.conversation().cwd)
        assertEquals("/projects/second", second.conversation().cwd)
        assertEquals(listOf("first", "second"), projects.selections)
    }

    @Test fun leavingKeepsAnUnfinishedSelectionOwnedByTheViewModel() = runTest {
        val projects = ProjectsScenario().also { it.pending = CompletableDeferred() }
        val model = createOpeningModel("project", projects.mock)
        val observer = backgroundScope.launch { model.state.collect() }
        assertFalse(model.conversation().composer.inputEnabled)
        observer.cancel()
        projects.pending!!.complete(Unit)
        runCurrent()
        assertEquals("/projects/project", model.conversation().cwd)
        assertEquals("/projects/project", projects.state.value.chat.data.cwd)
    }

    @Test fun resubscribingToAChatDoesNotSelectItsProjectAgain() = runTest {
        val projects = ProjectsScenario()
        val model = createOpeningModel("project", projects.mock)
        val observer = backgroundScope.launch { model.state.collect() }
        runCurrent()
        observer.cancel()
        backgroundScope.launch { model.state.collect() }
        runCurrent()
        assertEquals("/projects/project", model.conversation().cwd)
        assertTrue(model.conversation().composer.inputEnabled)
        assertEquals(listOf("project"), projects.selections)
    }

    @Test fun clearingTheOwnerCancelsANonCooperativeSelection() = runTest {
        val released = CompletableDeferred<Unit>()
        val state = MutableStateFlow(ProjectChatsState(ProjectsState(), chat = ChatState.NotStarted()))
        val projects = mockk<ProjectChats> {
            every { this@mockk.state } returns state
            every { rejectedPrompts } returns emptyFlow()
            every { setChatOpen(any(), any(), any()) } returns Unit
            coEvery { select(any()) } coAnswers {
                withContext(NonCancellable) { released.await() }
                Result.Success("/projects/project")
            }
        }
        val model = createOpeningModel("project", projects)
        val store = ViewModelStore().apply { put("chat", model) }
        store.clear()
        released.complete(Unit)
        runCurrent()
        assertFalse(model.conversation().composer.inputEnabled)
        assertEquals("/projects/project", model.conversation().cwd)
    }

    @Test fun clearingTheOwnerIgnoresALateSelectionFailure() = runTest {
        val released = CompletableDeferred<Unit>()
        val projects = ProjectsScenario()
        coEvery { projects.mock.select(any()) } coAnswers {
            withContext(NonCancellable) { released.await() }
            throw IllegalStateException("Late failure")
        }
        val model = createOpeningModel("project", projects.mock)
        val store = ViewModelStore().apply { put("chat", model) }
        store.clear()
        released.complete(Unit)
        runCurrent()
        assertFalse(model.conversation().composer.inputEnabled)
        assertEquals("/projects/project", model.conversation().cwd)
    }

    @Test fun clearingTheOwnerCancelsAnUnfinishedSelection() = runTest {
        val projects = ProjectsScenario().also { it.pending = CompletableDeferred() }
        val model = createOpeningModel("project", projects.mock)
        val store = ViewModelStore()
        store.put("chat", model)
        store.clear()
        projects.pending!!.complete(Unit)
        runCurrent()
        assertEquals("/projects/project", model.conversation().cwd)
        assertNull(projects.state.value.chat.data.cwd)
    }

    @Test fun anUnexpectedSelectionFailureIsShownAndANewEntryCanOpen() = runTest {
        val projects = ProjectsScenario().apply { selectionFailure = IllegalStateException() }
        val model = createOpeningModel("project", projects.mock)
        assertEquals(UiText.Resource(R.string.chat_error_open_project), assertIs<ChatUiState.Failed>(model.state.value).error)
        projects.selectionFailure = null
        val opened = createOpeningModel("project", projects.mock)
        assertEquals("/projects/project", opened.conversation().cwd)
        assertTrue(opened.conversation().composer.inputEnabled)
    }

}
