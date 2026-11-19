package com.zoffl.mybot.ui.chat

import com.zoffl.mybot.gateway.search.SearchProcess

import com.zoffl.mybot.gateway.search.SearchEngineNames

import android.app.Application

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import io.mockk.mockk
import io.mockk.every
import io.mockk.coEvery

import com.zoffl.mybot.stateful.search.StoredWebSearch
import com.zoffl.mybot.fixtures.mockSearch
import com.zoffl.mybot.stateful.readiness.Readiness
import kotlin.test.assertIs
import com.zoffl.mybot.stateful.device.DeviceControlState
import com.zoffl.mybot.stateful.search.SearchSetupState
import com.zoffl.mybot.stateful.search.SearchSettings
import com.zoffl.mybot.stateful.settings.ScreenCredentialState
import com.zoffl.mybot.ui.readyProvider
import com.zoffl.mybot.ui.readySearch

import com.zoffl.mybot.ui.createChatViewModel
import com.zoffl.mybot.stateful.chat.mockChatActions
import com.zoffl.mybot.ui.createChatRouteViewModel
import com.zoffl.mybot.ui.TestComponentState
import com.zoffl.mybot.ui.TestComponents
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.projects.ProjectChatsState
import com.zoffl.mybot.stateful.projects.ProjectsState
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.stateful.settings.CredentialKind
import com.zoffl.mybot.stateful.search.SearchPreferences
import java.io.File
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.SavedStateHandle
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import kotlinx.coroutines.ExperimentalCoroutinesApi

@OptIn(ExperimentalCoroutinesApi::class)
class ChatRouteViewModelTest {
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

    @Test fun chatRootObservesSharedRouteOperationsWithoutCompose() = runTest {
        val service = readyService()
        service.update { it.copy(chat = ChatState(phase = ChatPhase.Ready, cwd = "/projects/first")) }
        val projects = ProjectsScenario().also { it.pending = CompletableDeferred() }
        val routes = ChatRouteRegistry(service.readiness, projects.mock, mockSearch(service.search))
        val route = createChatRouteViewModel(service, "first", projects.mock, ::loadedSearch, routes = routes)
        val composer = createChatViewModel(SavedStateHandle(), "/projects/first", service, actions = mockChatActions({}, null, {}),
            route = routes[route.state.value.routeId].assertSuccess().state)
        composer.editPrompt(ChatDraftPrompt("Draft"))
        assertTrue(composer.state.value.context.routeAccess == ChatRouteAccess.Opening)
        assertFalse(composer.canSubmitNow())
        route.resume()
        projects.pending!!.complete(Unit)
        runCurrent()
        assertFalse(composer.state.value.context.routeAccess == ChatRouteAccess.Opening)
        assertTrue(composer.canSubmitNow())
        assertEquals("Draft", composer.state.value.composer.draft.prompt.text)
        assertTrue(composer.canSubmitNow())
    }

    @Test fun routeRegistryRetiresTheComponentWithItsOwningViewModel() {
        val saved = SavedStateHandle()
        val service = readyService()
        val projects = ProjectsScenario()
        val routes = ChatRouteRegistry(service.readiness, projects.mock, mockSearch(service.search))
        val first = createChatRouteViewModel(service, "first", projects.mock, ::loadedSearch, saved, routes = routes)
        val component = routes[first.state.value.routeId].assertSuccess()
        assertSame(first.state, component.state)
        val store = ViewModelStore().apply { put("route", first) }
        store.clear()
        assertEquals("The chat route is unavailable.", routes[first.state.value.routeId].assertFailure())
        val second = createChatRouteViewModel(service, "first", projects.mock, ::loadedSearch, saved, routes = routes)
        assertEquals(first.state.value.routeId, second.state.value.routeId)
        assertTrue(component !== routes[second.state.value.routeId].assertSuccess())
    }

    @Test fun cancelledRouteIsReplacedBeforeCancellationCleanupRuns() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val saved = SavedStateHandle()
        val service = readyService()
        val projects = ProjectsScenario()
        val routes = ChatRouteRegistry(service.readiness, projects.mock, mockSearch(service.search))
        val first = createChatRouteViewModel(service, "first", projects.mock, ::loadedSearch, saved, routes = routes)
        val firstComponent = routes[first.state.value.routeId].assertSuccess()
        val firstStore = ViewModelStore().apply { put("route", first) }
        firstStore.clear()
        val second = createChatRouteViewModel(service, "first", projects.mock, ::loadedSearch, saved, routes = routes)
        val secondStore = ViewModelStore().apply { put("route", second) }
        try {
            assertEquals(first.state.value.routeId, second.state.value.routeId)
            val secondComponent = routes[second.state.value.routeId].assertSuccess()
            assertTrue(firstComponent !== secondComponent)
            runCurrent()
            assertSame(secondComponent, routes[second.state.value.routeId].assertSuccess())
        } finally { secondStore.clear() }
    }

    @Test fun restoredChatLoadsPersistedSearchWithoutOpeningTheHomeScreen() = runTest {
        val service = readyService()
        service.update { it.copy(searchSettings = Readiness.Loading) }
        File(directory.root, "search.json").writeText("""{"engines":["fixture"],"defaultEngine":"fixture"}""")
        val search = StoredWebSearch(mockk<Application> { every { noBackupFilesDir } returns directory.root }, UnconfinedTestDispatcher(testScheduler),
            mockk<SearchEngineNames> { coEvery { load() } coAnswers { val load: suspend () -> Map<String, String> = mockk<suspend () -> Map<String, String>> {
                coEvery { this@mockk.invoke() } coAnswers { mapOf("fixture" to "Fixture") }
            }; load() } },
            mockk<SearchProcess> { coEvery { execute(any()) } coAnswers { val request: suspend (JsonObject) -> Result<JsonElement, String> = mockk<suspend (JsonObject) -> Result<JsonElement, String>> {
                coEvery { this@mockk.invoke(any()) } coAnswers {
            error("Loading saved search must not request the catalogue")
        }
            }; request(firstArg<JsonObject>()) } })
        val projects = ProjectsScenario()
        val model = createChatRouteViewModel(service, "project", projects.mock, search::load, search = search.state)
        model.resume()
        runCurrent()
        assertTrue(search.state.value is Readiness.Ready)
        assertEquals("fixture", assertIs<Readiness.Ready<SearchPreferences>>(search.state.value).state.defaultEngine)
        assertEquals(listOf("project"), projects.selections)
        assertEquals("/projects/project", model.state.value.cwd)
        assertFalse(model.state.value.isOpeningProject)
    }

    @Test fun searchLoadFailureDoesNotOpenChatAndIsShownOnTheRoute() = runTest {
        val service = readyService()
        service.update { it.copy(searchSettings = Readiness.Loading) }
        val projects = ProjectsScenario()
        val model = createChatRouteViewModel(service, "project", projects.mock, { Result.Failure("Could not load search settings.") })
        model.resume()
        runCurrent()
        assertTrue(projects.selections.isEmpty())
        assertNull(model.state.value.cwd)
        assertFalse(model.state.value.isOpeningProject)
        assertEquals("Could not load search settings.", model.state.value.error)
    }

    @Test fun restoredContextIsPublishedOnlyAfterItsRegistryEntryIsSelected() = runTest {
        val pending = CompletableDeferred<Unit>()
        val projects = ProjectsScenario().also { it.pending = pending }
        val model = createChatRouteViewModel(readyService(), "project", projects.mock, ::loadedSearch)
        assertNull(model.state.value.cwd)
        model.resume()
        assertNull(model.state.value.cwd)
        assertTrue(model.state.value.isOpeningProject)
        pending.complete(Unit)
        runCurrent()
        assertEquals("/projects/project", model.state.value.cwd)
        assertFalse(model.state.value.isOpeningProject)
    }

    @Test fun savedChatWaitsForSearchSetupBeforePublishingItsFolder() = runTest {
        val service = readyService()
        service.update { it.copy(searchSettings = Readiness.Partial(SearchSetupState(SearchSettings()))) }
        val projects = ProjectsScenario()
        val model = createChatRouteViewModel(service, "project", projects.mock, ::loadedSearch)
        model.resume()
        assertTrue(projects.selections.isEmpty())
        assertTrue(model.state.value.isOpeningProject)
        assertNull(model.state.value.cwd)
        service.update { it.copy(searchSettings = readySearch()) }
        runCurrent()
        assertEquals(listOf("project"), projects.selections)
        assertEquals("/projects/project", model.state.value.cwd)
    }

    @Test fun removingDefaultSearchClosesChat() = runTest {
        val service = readyService()
        val projects = ProjectsScenario()
        val model = createChatRouteViewModel(service, "project", projects.mock, ::loadedSearch)
        model.resume()
        service.update { it.copy(searchSettings = Readiness.Partial(SearchSetupState(SearchSettings()))) }
        runCurrent()
        assertTrue(model.state.value.setupRequired)
    }

    @Test fun theEntryLoadsItsOwnLaunchArgumentAndRestoresItWhenResumed() = runTest {
        val projects = ProjectsScenario()
        val first = createChatRouteViewModel(readyService(), "first", projects.mock, ::loadedSearch)
        val second = createChatRouteViewModel(readyService(), "second", projects.mock, ::loadedSearch)
        first.resume()
        assertEquals("/projects/first", first.state.value.cwd)
        second.resume()
        assertEquals("/projects/second", second.state.value.cwd)
        assertEquals("/projects/first", first.state.value.cwd)
        first.resume()
        assertEquals(listOf("first", "second", "first"), projects.selections)
        assertEquals("/projects/first", first.state.value.cwd)
    }

    @Test fun leavingKeepsAnUnfinishedSelectionOwnedByTheViewModel() = runTest {
        val projects = ProjectsScenario().also { it.pending = CompletableDeferred() }
        val model = createChatRouteViewModel(readyService(), "project", projects.mock, ::loadedSearch)
        val observer = backgroundScope.launch { model.state.collect() }
        model.resume()
        assertTrue(model.state.value.isOpeningProject)
        observer.cancel()
        projects.pending!!.complete(Unit)
        runCurrent()
        assertEquals("/projects/project", model.state.value.cwd)
        assertEquals("/projects/project", projects.state.value.chat.cwd)
    }

    @Test fun selectionWaitsForRequiredSetupWithoutChangingOtherScreenState() = runTest {
        val service = TestComponents()
        val projects = ProjectsScenario()
        val model = createChatRouteViewModel(service, "project", projects.mock, ::loadedSearch)
        model.resume()
        assertTrue(projects.selections.isEmpty())
        service.update { readyService().snapshot() }
        runCurrent()
        assertEquals(listOf("project"), projects.selections)
        assertEquals("/projects/project", model.state.value.cwd)
    }
    @Test fun readinessLossBelongsToTheChatEntry() = runTest {
        val service = readyService()
        val model = createChatRouteViewModel(service, "project", ProjectsScenario().mock, ::loadedSearch)
        model.resume()
        service.update { it.copy(device = Readiness.NotSetUp) }
        runCurrent()
        assertTrue(model.state.value.setupRequired)
        assertEquals(Readiness.NotSetUp, service.snapshot().device)
    }

    @Test fun reselectionRetainsTheComposerFolderUntilItCompletes() = runTest {
        val projects = ProjectsScenario()
        val model = createChatRouteViewModel(readyService(), "project", projects.mock, ::loadedSearch)
        model.resume()
        projects.pending = CompletableDeferred()
        model.resume()
        assertEquals("/projects/project", model.state.value.cwd)
        assertTrue(model.state.value.isOpeningProject)
        projects.pending!!.complete(Unit)
        runCurrent()
        assertFalse(model.state.value.isOpeningProject)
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
        val model = createChatRouteViewModel(service, "project", projects, ::loadedSearch)
        model.resume()
        service.update { it.copy(device = Readiness.NotSetUp) }
        runCurrent()
        released.complete(Unit)
        runCurrent()
        assertTrue(model.state.value.setupRequired)
        assertFalse(model.state.value.isOpeningProject)
        assertNull(model.state.value.cwd)
    }

    @Test fun clearingTheOwnerCancelsAnUnfinishedSelection() = runTest {
        val projects = ProjectsScenario().also { it.pending = CompletableDeferred() }
        val model = createChatRouteViewModel(readyService(), "project", projects.mock, ::loadedSearch)
        val store = ViewModelStore()
        store.put("chat", model)
        model.resume()
        store.clear()
        projects.pending!!.complete(Unit)
        runCurrent()
        assertNull(model.state.value.cwd)
        assertNull(projects.state.value.chat.cwd)
    }

    @Test fun anUnexpectedSelectionFailureIsShownAndCanBeRetried() = runTest {
        val projects = ProjectsScenario().apply { selectionFailure = IllegalStateException() }
        val model = createChatRouteViewModel(readyService(), "project", projects.mock, ::loadedSearch)
        model.resume()
        assertEquals("Could not open the project.", model.state.value.error)
        assertFalse(model.state.value.isOpeningProject)
        projects.selectionFailure = null
        model.resume()
        assertEquals("/projects/project", model.state.value.cwd)
        assertNull(model.state.value.error)
    }

}
