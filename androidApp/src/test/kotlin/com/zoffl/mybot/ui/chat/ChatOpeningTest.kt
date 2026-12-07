package com.zoffl.mybot.ui.chat

import android.app.Application
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.fixtures.fixtureReadiness
import com.zoffl.mybot.fixtures.fixtureSearchCatalogue
import com.zoffl.mybot.fixtures.mockConversation
import com.zoffl.mybot.fixtures.mockSearch
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.stateful.chat.mockChatActions
import com.zoffl.mybot.stateful.device.DeviceControlState
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.projects.ProjectChatsState
import com.zoffl.mybot.stateful.projects.ProjectSessionState
import com.zoffl.mybot.stateful.projects.ProjectsState
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.search.SearchEngine
import com.zoffl.mybot.stateful.search.SearchPreferences
import com.zoffl.mybot.stateful.search.SearchSettings
import com.zoffl.mybot.stateful.search.SearchSetupState
import com.zoffl.mybot.stateful.search.SearchState
import com.zoffl.mybot.stateful.search.StoredWebSearch
import com.zoffl.mybot.stateful.settings.CredentialKind
import com.zoffl.mybot.stateful.settings.ScreenCredentialState
import com.zoffl.mybot.ui.TestComponentState
import com.zoffl.mybot.ui.TestComponents
import com.zoffl.mybot.ui.readyProvider
import com.zoffl.mybot.ui.readySearch
import com.zoffl.mybot.util.Result
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.io.File
import kotlin.test.assertIs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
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
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class ChatOpeningTest {
    @get:Rule val directory = TemporaryFolder()

    private suspend fun loadedSearch() = Result.Success(Unit)

    @Before fun setUp() { Dispatchers.setMain(UnconfinedTestDispatcher()) }
    @After fun tearDown() { Dispatchers.resetMain() }

    private fun readyService() = TestComponents(TestComponentState(searchSettings = readySearch(), provider = readyProvider(),
        credentialStatus = Readiness.Ready(ScreenCredentialState(CredentialKind.Pin)), device = Readiness.Ready(DeviceControlState())))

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

    private fun createOpeningModel(components: TestComponents, projectFolder: String?, sessions: ProjectChats,
        loadSearch: suspend () -> Result<Unit, String>, saved: SavedStateHandle = SavedStateHandle(),
        search: StateFlow<SearchState> = components.search): ChatViewModel {
        val cwd = projectFolder?.let { "/projects/$it" } ?: "/workspace"
        val session = MutableStateFlow(ProjectSessionState("fixture", cwd, ChatState(cwd = cwd)))
        val actions = mockConversation(session, mockChatActions({}, null, {}))
        every { sessions.context(cwd) } returns Result.Success(actions)
        val readiness = if (search === components.search) components.readiness else
            fixtureReadiness(components.providers, components.device, components.credentials, search, Dispatchers.Unconfined)
        return ChatViewModel(saved.apply { set("project-folder", projectFolder) }, sessions, readiness,
            mockSearch(search, loadSearch), mockk<DictationSessions> {
                every { create() } returns mockk<DictationSession>(relaxed = true) {
                    every { state } returns MutableStateFlow(DictationState())
                    every { transcripts } returns emptyFlow()
                }
            }, mockk(relaxed = true), mockk(relaxed = true), mockk {
                coEvery { readInstructions(any()) } returns Result.Success(null)
            })
    }

    @Test fun directoryRemainsFixedWhileOpeningAndAfterLaunchArgumentsChange() = runTest {
        val projects = ProjectsScenario().also { it.pending = CompletableDeferred() }
        val saved = SavedStateHandle()
        val model = createOpeningModel(readyService(), "first", projects.mock, ::loadedSearch, saved)
        assertEquals("/projects/first", model.cwd)
        assertEquals("/projects/first", model.state.value.history.cwd)
        assertTrue(model.state.value.context.isOpeningProject)
        saved["project-folder"] = "second"
        saved["cwd"] = "/projects/second"
        projects.pending!!.complete(Unit)
        runCurrent()
        assertEquals("/projects/first", model.cwd)
        assertEquals("/projects/first", model.state.value.history.cwd)
        assertFalse(model.state.value.context.isOpeningProject)
        assertEquals(listOf("first"), projects.selections)
    }

    @Test fun generalChatHasItsDirectoryBeforeOpeningCompletes() = runTest {
        val projects = ProjectsScenario().also { it.pending = CompletableDeferred() }
        val model = createOpeningModel(readyService(), null, projects.mock, ::loadedSearch)
        assertEquals("/workspace", model.cwd)
        assertTrue(model.state.value.context.isOpeningProject)
        projects.pending!!.complete(Unit)
        runCurrent()
        assertEquals("/workspace", model.cwd)
        assertEquals(listOf<String?>(null), projects.selections)
    }

    @Test fun restoredChatLoadsPersistedSearchWithoutOpeningTheHomeScreen() = runTest {
        val service = readyService()
        service.update { it.copy(searchSettings = Readiness.Loading) }
        File(directory.root, "search.json").writeText("""{"engines":["fixture"],"defaultEngine":"fixture"}""")
        val search = StoredWebSearch(mockk<Application> { every { noBackupFilesDir } returns directory.root }, UnconfinedTestDispatcher(testScheduler),
            fixtureSearchCatalogue(listOf(SearchEngine("fixture", "Fixture", false, false))))
        val projects = ProjectsScenario()
        val model = createOpeningModel(service, "project", projects.mock, search::load, search = search.state)
        runCurrent()
        assertTrue(search.state.value is Readiness.Ready)
        assertEquals("fixture", assertIs<Readiness.Ready<SearchPreferences>>(search.state.value).state.defaultEngine)
        assertEquals(listOf("project"), projects.selections)
        assertEquals("/projects/project", model.cwd)
        assertFalse(model.state.value.context.isOpeningProject)
    }

    @Test fun searchLoadFailureDoesNotOpenChatAndIsShownOnTheChat() = runTest {
        val service = readyService()
        service.update { it.copy(searchSettings = Readiness.Loading) }
        val projects = ProjectsScenario()
        val model = createOpeningModel(service, "project", projects.mock, { Result.Failure("Could not load search settings.") })
        runCurrent()
        assertTrue(projects.selections.isEmpty())
        assertEquals("/projects/project", model.cwd)
        assertFalse(model.state.value.context.isOpeningProject)
        assertEquals("Could not load search settings.", model.state.value.context.error)
    }

    @Test fun conversationBecomesAvailableOnlyAfterSelectionCompletes() = runTest {
        val pending = CompletableDeferred<Unit>()
        val projects = ProjectsScenario().also { it.pending = pending }
        val model = createOpeningModel(readyService(), "project", projects.mock, ::loadedSearch)
        assertEquals("/projects/project", model.cwd)
        assertTrue(model.state.value.context.isOpeningProject)
        pending.complete(Unit)
        runCurrent()
        assertEquals("/projects/project", model.cwd)
        assertFalse(model.state.value.context.isOpeningProject)
    }

    @Test fun savedChatWaitsForSearchSetupBeforeOpening() = runTest {
        val service = readyService()
        service.update { it.copy(searchSettings = Readiness.Partial(SearchSetupState(SearchSettings()))) }
        val projects = ProjectsScenario()
        val model = createOpeningModel(service, "project", projects.mock, ::loadedSearch)
        assertTrue(projects.selections.isEmpty())
        assertTrue(model.state.value.context.isOpeningProject)
        assertEquals("/projects/project", model.cwd)
        service.update { it.copy(searchSettings = readySearch()) }
        runCurrent()
        assertEquals(listOf("project"), projects.selections)
        assertEquals("/projects/project", model.cwd)
    }

    @Test fun removingDefaultSearchClosesChat() = runTest {
        val service = readyService()
        val projects = ProjectsScenario()
        val model = createOpeningModel(service, "project", projects.mock, ::loadedSearch)
        service.update { it.copy(searchSettings = Readiness.Partial(SearchSetupState(SearchSettings()))) }
        runCurrent()
        assertTrue(model.state.value.context.setupRequired)
    }

    @Test fun eachEntryLoadsTheProjectFromItsLaunchArgumentOnce() = runTest {
        val projects = ProjectsScenario()
        val first = createOpeningModel(readyService(), "first", projects.mock, ::loadedSearch)
        val second = createOpeningModel(readyService(), "second", projects.mock, ::loadedSearch)
        assertEquals("/projects/first", first.cwd)
        assertEquals("/projects/second", second.cwd)
        assertEquals(listOf("first", "second"), projects.selections)
    }

    @Test fun leavingKeepsAnUnfinishedSelectionOwnedByTheViewModel() = runTest {
        val projects = ProjectsScenario().also { it.pending = CompletableDeferred() }
        val model = createOpeningModel(readyService(), "project", projects.mock, ::loadedSearch)
        val observer = backgroundScope.launch { model.state.collect() }
        assertTrue(model.state.value.context.isOpeningProject)
        observer.cancel()
        projects.pending!!.complete(Unit)
        runCurrent()
        assertEquals("/projects/project", model.cwd)
        assertEquals("/projects/project", projects.state.value.chat.cwd)
    }

    @Test fun selectionWaitsForRequiredSetupWithoutChangingOtherScreenState() = runTest {
        val service = TestComponents()
        val projects = ProjectsScenario()
        val model = createOpeningModel(service, "project", projects.mock, ::loadedSearch)
        assertTrue(projects.selections.isEmpty())
        service.update { readyService().snapshot() }
        runCurrent()
        assertEquals(listOf("project"), projects.selections)
        assertEquals("/projects/project", model.cwd)
    }
    @Test fun readinessLossBelongsToTheChatEntry() = runTest {
        val service = readyService()
        val model = createOpeningModel(service, "project", ProjectsScenario().mock, ::loadedSearch)
        service.update { it.copy(device = Readiness.NotSetUp) }
        runCurrent()
        assertTrue(model.state.value.context.setupRequired)
        assertEquals(Readiness.NotSetUp, service.snapshot().device)
    }

    @Test fun resubscribingToAChatDoesNotSelectItsProjectAgain() = runTest {
        val projects = ProjectsScenario()
        val model = createOpeningModel(readyService(), "project", projects.mock, ::loadedSearch)
        val observer = backgroundScope.launch { model.state.collect() }
        runCurrent()
        observer.cancel()
        backgroundScope.launch { model.state.collect() }
        runCurrent()
        assertEquals("/projects/project", model.cwd)
        assertFalse(model.state.value.context.isOpeningProject)
        assertEquals(listOf("project"), projects.selections)
    }

    @Test fun readinessLossCannotBeOverwrittenByANonCooperativeSelection() = runTest {
        val released = CompletableDeferred<Unit>()
        val state = MutableStateFlow(ProjectChatsState(ProjectsState(), ChatState()))
        val projects = mockk<ProjectChats> {
            every { this@mockk.state } returns state
            coEvery { select(any()) } coAnswers {
                withContext(NonCancellable) { released.await() }
                Result.Success("/projects/project")
            }
        }
        val service = readyService()
        val model = createOpeningModel(service, "project", projects, ::loadedSearch)
        service.update { it.copy(device = Readiness.NotSetUp) }
        runCurrent()
        released.complete(Unit)
        runCurrent()
        assertTrue(model.state.value.context.setupRequired)
        assertFalse(model.state.value.context.isOpeningProject)
        assertEquals("/projects/project", model.cwd)
    }

    @Test fun readinessLossCannotBeOverwrittenByALateSelectionFailure() = runTest {
        val released = CompletableDeferred<Unit>()
        val projects = ProjectsScenario()
        coEvery { projects.mock.select(any()) } coAnswers {
            withContext(NonCancellable) { released.await() }
            throw IllegalStateException("Late failure")
        }
        val service = readyService()
        val model = createOpeningModel(service, "project", projects.mock, ::loadedSearch)
        service.update { it.copy(device = Readiness.NotSetUp) }
        runCurrent()
        released.complete(Unit)
        runCurrent()
        assertTrue(model.state.value.context.setupRequired)
        assertFalse(model.state.value.context.isOpeningProject)
        assertNull(model.state.value.context.error)
        assertEquals("/projects/project", model.cwd)
    }

    @Test fun clearingTheOwnerCancelsAnUnfinishedSelection() = runTest {
        val projects = ProjectsScenario().also { it.pending = CompletableDeferred() }
        val model = createOpeningModel(readyService(), "project", projects.mock, ::loadedSearch)
        val store = ViewModelStore()
        store.put("chat", model)
        store.clear()
        projects.pending!!.complete(Unit)
        runCurrent()
        assertEquals("/projects/project", model.cwd)
        assertNull(projects.state.value.chat.cwd)
    }

    @Test fun anUnexpectedSelectionFailureIsShownAndANewEntryCanOpen() = runTest {
        val projects = ProjectsScenario().apply { selectionFailure = IllegalStateException() }
        val model = createOpeningModel(readyService(), "project", projects.mock, ::loadedSearch)
        assertEquals("Could not open the project.", model.state.value.context.error)
        assertFalse(model.state.value.context.isOpeningProject)
        projects.selectionFailure = null
        val opened = createOpeningModel(readyService(), "project", projects.mock, ::loadedSearch)
        assertEquals("/projects/project", opened.cwd)
        assertNull(opened.state.value.context.error)
    }

}
