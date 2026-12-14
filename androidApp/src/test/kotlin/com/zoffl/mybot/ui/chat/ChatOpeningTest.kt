package com.zoffl.mybot.ui.chat

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.fixtures.mockConversation
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.stateful.chat.mockChatActions
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.projects.ProjectChatsState
import com.zoffl.mybot.stateful.projects.ProjectLock
import com.zoffl.mybot.stateful.projects.ProjectSessionState
import com.zoffl.mybot.stateful.projects.ProjectsState
import com.zoffl.mybot.util.Result
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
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

@OptIn(ExperimentalCoroutinesApi::class)
class ChatOpeningTest {
    @Before fun setUp() { Dispatchers.setMain(UnconfinedTestDispatcher()) }
    @After fun tearDown() { Dispatchers.resetMain() }

    private class ProjectsScenario {
        val state = MutableStateFlow(ProjectChatsState(ProjectsState(), ChatState()))
        val selections = mutableListOf<String?>()
        var pending: CompletableDeferred<Unit>? = null
        var selectionFailure: Exception? = null
        val mock = mockk<ProjectChats> {
            every { this@mockk.state } returns this@ProjectsScenario.state
            coEvery { select(any()) } coAnswers {
                val projectFolder = firstArg<String?>()
                selections += projectFolder
                selectionFailure?.let { throw it }
                pending?.await()
                val cwd = projectFolder?.let { "/projects/$it" } ?: "/workspace"
                this@ProjectsScenario.state.value = ProjectChatsState(ProjectsState(), ChatState(cwd = cwd))
                Result.Success(cwd)
            }
        }
    }

    private fun createOpeningModel(projectFolder: String?, sessions: ProjectChats,
        saved: SavedStateHandle = SavedStateHandle()): ChatViewModel {
        val cwd = projectFolder?.let { "/projects/$it" } ?: "/workspace"
        val session = MutableStateFlow(ProjectSessionState("fixture", cwd, ChatState(cwd = cwd)))
        val actions = mockConversation(session, mockChatActions({}, null, {}))
        every { sessions.context(cwd) } returns Result.Success(actions)
        return ChatViewModel(saved.apply { set("project-folder", projectFolder) }, sessions, mockk<DictationSessions> {
            every { create() } returns mockk<DictationSession>(relaxed = true) {
                every { state } returns MutableStateFlow(DictationState())
                every { transcripts } returns emptyFlow()
            }
        }, mockk(relaxed = true), mockk(relaxed = true), mockk {
            coEvery { readInstructions(any()) } returns Result.Success(null)
        }, mockk(relaxed = true), ProjectLock())
    }

    @Test fun directoryRemainsFixedWhileOpeningAndAfterLaunchArgumentsChange() = runTest {
        val projects = ProjectsScenario().also { it.pending = CompletableDeferred() }
        val saved = SavedStateHandle()
        val model = createOpeningModel("first", projects.mock, saved)
        assertEquals("/projects/first", model.state.value.history.cwd)
        assertTrue(model.state.value.context.isOpeningProject)
        saved["project-folder"] = "second"
        saved["cwd"] = "/projects/second"
        projects.pending!!.complete(Unit)
        runCurrent()
        assertEquals("/projects/first", model.state.value.history.cwd)
        assertFalse(model.state.value.context.isOpeningProject)
        assertEquals(listOf("first"), projects.selections)
    }

    @Test fun generalChatHasItsDirectoryBeforeOpeningCompletes() = runTest {
        val projects = ProjectsScenario().also { it.pending = CompletableDeferred() }
        val model = createOpeningModel(null, projects.mock)
        assertEquals("/workspace", model.state.value.history.cwd)
        assertTrue(model.state.value.context.isOpeningProject)
        projects.pending!!.complete(Unit)
        runCurrent()
        assertEquals("/workspace", model.state.value.history.cwd)
        assertEquals(listOf<String?>(null), projects.selections)
    }

    @Test fun conversationBecomesAvailableOnlyAfterSelectionCompletes() = runTest {
        val pending = CompletableDeferred<Unit>()
        val projects = ProjectsScenario().also { it.pending = pending }
        val model = createOpeningModel("project", projects.mock)
        assertEquals("/projects/project", model.state.value.history.cwd)
        assertTrue(model.state.value.context.isOpeningProject)
        pending.complete(Unit)
        runCurrent()
        assertEquals("/projects/project", model.state.value.history.cwd)
        assertFalse(model.state.value.context.isOpeningProject)
    }

    @Test fun eachEntryLoadsTheProjectFromItsLaunchArgumentOnce() = runTest {
        val projects = ProjectsScenario()
        val first = createOpeningModel("first", projects.mock)
        val second = createOpeningModel("second", projects.mock)
        assertEquals("/projects/first", first.state.value.history.cwd)
        assertEquals("/projects/second", second.state.value.history.cwd)
        assertEquals(listOf("first", "second"), projects.selections)
    }

    @Test fun leavingKeepsAnUnfinishedSelectionOwnedByTheViewModel() = runTest {
        val projects = ProjectsScenario().also { it.pending = CompletableDeferred() }
        val model = createOpeningModel("project", projects.mock)
        val observer = backgroundScope.launch { model.state.collect() }
        assertTrue(model.state.value.context.isOpeningProject)
        observer.cancel()
        projects.pending!!.complete(Unit)
        runCurrent()
        assertEquals("/projects/project", model.state.value.history.cwd)
        assertEquals("/projects/project", projects.state.value.chat.cwd)
    }

    @Test fun resubscribingToAChatDoesNotSelectItsProjectAgain() = runTest {
        val projects = ProjectsScenario()
        val model = createOpeningModel("project", projects.mock)
        val observer = backgroundScope.launch { model.state.collect() }
        runCurrent()
        observer.cancel()
        backgroundScope.launch { model.state.collect() }
        runCurrent()
        assertEquals("/projects/project", model.state.value.history.cwd)
        assertFalse(model.state.value.context.isOpeningProject)
        assertEquals(listOf("project"), projects.selections)
    }

    @Test fun clearingTheOwnerCancelsANonCooperativeSelection() = runTest {
        val released = CompletableDeferred<Unit>()
        val state = MutableStateFlow(ProjectChatsState(ProjectsState(), ChatState()))
        val projects = mockk<ProjectChats> {
            every { this@mockk.state } returns state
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
        assertTrue(model.state.value.context.isOpeningProject)
        assertEquals("/projects/project", model.state.value.history.cwd)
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
        assertTrue(model.state.value.context.isOpeningProject)
        assertNull(model.state.value.context.error)
        assertEquals("/projects/project", model.state.value.history.cwd)
    }

    @Test fun clearingTheOwnerCancelsAnUnfinishedSelection() = runTest {
        val projects = ProjectsScenario().also { it.pending = CompletableDeferred() }
        val model = createOpeningModel("project", projects.mock)
        val store = ViewModelStore()
        store.put("chat", model)
        store.clear()
        projects.pending!!.complete(Unit)
        runCurrent()
        assertEquals("/projects/project", model.state.value.history.cwd)
        assertNull(projects.state.value.chat.cwd)
    }

    @Test fun anUnexpectedSelectionFailureIsShownAndANewEntryCanOpen() = runTest {
        val projects = ProjectsScenario().apply { selectionFailure = IllegalStateException() }
        val model = createOpeningModel("project", projects.mock)
        assertEquals("Could not open the project.", model.state.value.context.error)
        assertFalse(model.state.value.context.isOpeningProject)
        projects.selectionFailure = null
        val opened = createOpeningModel("project", projects.mock)
        assertEquals("/projects/project", opened.state.value.history.cwd)
        assertNull(opened.state.value.context.error)
    }

}
