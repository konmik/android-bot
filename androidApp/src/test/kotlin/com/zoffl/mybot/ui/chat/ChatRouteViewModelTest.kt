package com.zoffl.mybot.ui.chat

import com.zoffl.mybot.stateful.chat.ChatConversation
import com.zoffl.mybot.stateful.search.StoredWebSearch
import com.zoffl.mybot.stateful.readiness.Readiness
import kotlin.test.assertIs
import com.zoffl.mybot.stateful.device.DeviceControlState
import com.zoffl.mybot.stateful.search.SearchSetupState
import com.zoffl.mybot.stateful.search.SearchSettings
import com.zoffl.mybot.stateful.settings.ScreenCredentialState
import com.zoffl.mybot.ui.readyProvider
import com.zoffl.mybot.ui.readySearch

import com.zoffl.mybot.ui.createChatViewModel
import com.zoffl.mybot.stateful.chat.ChatActions
import androidx.compose.ui.text.input.TextFieldValue
import com.zoffl.mybot.ui.createChatRouteViewModel
import com.zoffl.mybot.ui.TestComponentState
import com.zoffl.mybot.ui.TestComponents
import com.zoffl.mybot.util.assertSuccess
import com.zoffl.mybot.util.assertFailure
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.stateful.chat.ChatProjects
import com.zoffl.mybot.stateful.projects.ProjectChatsState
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

    private class Projects : ChatProjects {
        override fun context(id: String): Result<ChatConversation, String> = error("Unexpected conversation access")
        override val state = MutableStateFlow(ProjectChatsState())
        val selections = mutableListOf<String?>()
        var pending: CompletableDeferred<Unit>? = null
        var selectionFailure: Exception? = null
        override suspend fun select(projectId: String?): Result<Unit, String> {
            selections += projectId
            selectionFailure?.let { throw it }
            pending?.await()
            state.value = ProjectChatsState(chat = ChatState(sessionId = projectId ?: "open-chat"))
            return Result.Success(Unit)
        }
    }

    @Test fun chatRootObservesSharedRouteOperationsWithoutCompose() = runTest {
        val service = readyService()
        service.update { it.copy(chat = ChatState(phase = ChatPhase.Ready, sessionId = "first")) }
        val projects = Projects().also { it.pending = CompletableDeferred() }
        val routes = ChatRouteRegistry()
        val route = createChatRouteViewModel(service, "first", projects, ::loadedSearch, routes = routes)
        val composer = createChatViewModel(SavedStateHandle(), "first", service, actions = ChatActions({}, null, {}),
            route = routes[route.state.value.routeId].assertSuccess().state)
        composer.editPrompt(TextFieldValue("Draft"))
        assertTrue(composer.state.value.assertSuccess().changingSession)
        assertFalse(composer.canSubmit())
        route.resume()
        projects.pending!!.complete(Unit)
        runCurrent()
        assertFalse(composer.state.value.assertSuccess().changingSession)
        assertTrue(composer.canSubmit())
        assertEquals("Draft", composer.state.value.assertSuccess().composer.prompt.text)
        assertTrue(composer.canSubmit())
    }

    @Test fun routeRegistryRetiresTheComponentWithItsOwningViewModel() {
        val routes = ChatRouteRegistry()
        val saved = SavedStateHandle()
        val service = readyService()
        val first = createChatRouteViewModel(service, "first", Projects(), ::loadedSearch, saved, routes = routes)
        val component = routes[first.state.value.routeId].assertSuccess()
        assertSame(first.state, component.state)
        val store = ViewModelStore().apply { put("route", first) }
        store.clear()
        assertEquals("The chat route is unavailable.", routes[first.state.value.routeId].assertFailure())
        val second = createChatRouteViewModel(service, "first", Projects(), ::loadedSearch, saved, routes = routes)
        assertEquals(first.state.value.routeId, second.state.value.routeId)
        assertTrue(component !== routes[second.state.value.routeId].assertSuccess())
    }

    @Test fun cancelledRouteIsReplacedBeforeCancellationCleanupRuns() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val routes = ChatRouteRegistry()
        val saved = SavedStateHandle()
        val service = readyService()
        val first = createChatRouteViewModel(service, "first", Projects(), ::loadedSearch, saved, routes = routes)
        val firstComponent = routes[first.state.value.routeId].assertSuccess()
        val firstStore = ViewModelStore().apply { put("route", first) }
        firstStore.clear()
        val second = createChatRouteViewModel(service, "first", Projects(), ::loadedSearch, saved, routes = routes)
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
        val search = StoredWebSearch(directory.root, UnconfinedTestDispatcher(testScheduler), { mapOf("fixture" to "Fixture") }) {
            error("Loading saved search must not request the catalogue")
        }
        val projects = Projects()
        val model = createChatRouteViewModel(service, "project", projects, search::load, SavedStateHandle(mapOf("session-id" to "saved")), search.state)
        model.resume()
        runCurrent()
        assertTrue(search.state.value is Readiness.Ready)
        assertEquals("fixture", assertIs<Readiness.Ready<SearchPreferences>>(search.state.value).state.defaultEngine)
        assertEquals(listOf("project"), projects.selections)
        assertEquals("project", model.state.value.sessionId)
        assertFalse(model.state.value.loading)
    }

    @Test fun searchLoadFailureDoesNotOpenChatAndIsShownOnTheRoute() = runTest {
        val service = readyService()
        service.update { it.copy(searchSettings = Readiness.Loading) }
        val projects = Projects()
        val model = createChatRouteViewModel(service, "project", projects, { Result.Failure("Could not load search settings.") })
        model.resume()
        runCurrent()
        assertTrue(projects.selections.isEmpty())
        assertNull(model.state.value.sessionId)
        assertFalse(model.state.value.loading)
        assertEquals("Could not load search settings.", model.state.value.error)
    }

    @Test fun restoredContextIsPublishedOnlyAfterItsRegistryEntryIsSelected() = runTest {
        val pending = CompletableDeferred<Unit>()
        val projects = Projects().also { it.pending = pending }
        val model = createChatRouteViewModel(readyService(), "project", projects, ::loadedSearch,
            SavedStateHandle(mapOf("session-id" to "saved")))
        assertNull(model.state.value.sessionId)
        model.resume()
        assertNull(model.state.value.sessionId)
        assertTrue(model.state.value.loading)
        pending.complete(Unit)
        runCurrent()
        assertEquals("project", model.state.value.sessionId)
        assertFalse(model.state.value.loading)
    }

    @Test fun savedChatWaitsForSearchSetupBeforePublishingItsSession() = runTest {
        val service = readyService()
        service.update { it.copy(searchSettings = Readiness.Partial(SearchSetupState(SearchSettings()))) }
        val projects = Projects()
        val model = createChatRouteViewModel(service, "project", projects, ::loadedSearch, SavedStateHandle(mapOf("session-id" to "saved")))
        model.resume()
        assertTrue(projects.selections.isEmpty())
        assertTrue(model.state.value.loading)
        assertNull(model.state.value.sessionId)
        service.update { it.copy(searchSettings = readySearch()) }
        runCurrent()
        assertEquals(listOf("project"), projects.selections)
        assertEquals("project", model.state.value.sessionId)
    }

    @Test fun removingDefaultSearchClosesChat() = runTest {
        val service = readyService()
        val projects = Projects()
        val model = createChatRouteViewModel(service, "project", projects, ::loadedSearch)
        model.resume()
        service.update { it.copy(searchSettings = Readiness.Partial(SearchSetupState(SearchSettings()))) }
        runCurrent()
        assertTrue(model.state.value.setupRequired)
    }

    @Test fun theEntryLoadsItsOwnLaunchArgumentAndRestoresItWhenResumed() = runTest {
        val projects = Projects()
        val first = createChatRouteViewModel(readyService(), "first", projects, ::loadedSearch)
        val second = createChatRouteViewModel(readyService(), "second", projects, ::loadedSearch)
        first.resume()
        assertEquals("first", first.state.value.sessionId)
        second.resume()
        assertEquals("second", second.state.value.sessionId)
        assertEquals("first", first.state.value.sessionId)
        first.resume()
        assertEquals(listOf("first", "second", "first"), projects.selections)
        assertEquals("first", first.state.value.sessionId)
    }

    @Test fun leavingKeepsAnUnfinishedSelectionOwnedByTheViewModel() = runTest {
        val projects = Projects().also { it.pending = CompletableDeferred() }
        val model = createChatRouteViewModel(readyService(), "project", projects, ::loadedSearch)
        val observer = backgroundScope.launch { model.state.collect() }
        model.resume()
        assertTrue(model.state.value.loading)
        observer.cancel()
        projects.pending!!.complete(Unit)
        runCurrent()
        assertEquals("project", model.state.value.sessionId)
        assertEquals("project", projects.state.value.chat.sessionId)
    }

    @Test fun selectionWaitsForRequiredSetupWithoutChangingOtherScreenState() = runTest {
        val service = TestComponents()
        val projects = Projects()
        val model = createChatRouteViewModel(service, "project", projects, ::loadedSearch)
        model.resume()
        assertTrue(projects.selections.isEmpty())
        service.update { readyService().snapshot() }
        runCurrent()
        assertEquals(listOf("project"), projects.selections)
        assertEquals("project", model.state.value.sessionId)
    }
    @Test fun readinessLossBelongsToTheChatEntry() = runTest {
        val service = readyService()
        val model = createChatRouteViewModel(service, "project", Projects(), ::loadedSearch)
        model.resume()
        service.update { it.copy(device = Readiness.NotSetUp) }
        runCurrent()
        assertTrue(model.state.value.setupRequired)
        assertEquals(Readiness.NotSetUp, service.snapshot().device)
    }

    @Test fun reselectionRetainsTheComposerSessionUntilItCompletes() = runTest {
        val projects = Projects()
        val model = createChatRouteViewModel(readyService(), "project", projects, ::loadedSearch)
        model.resume()
        projects.pending = CompletableDeferred()
        model.resume()
        assertEquals("project", model.state.value.sessionId)
        assertTrue(model.state.value.loading)
        projects.pending!!.complete(Unit)
        runCurrent()
        assertFalse(model.state.value.loading)
    }

    @Test fun readinessLossCannotBeOverwrittenByANonCooperativeSelection() = runTest {
        val released = CompletableDeferred<Unit>()
        val projects = object : ChatProjects {
        override fun context(id: String): Result<ChatConversation, String> = error("Unexpected conversation access")
            override val state = MutableStateFlow(ProjectChatsState())
            override suspend fun select(projectId: String?): Result<Unit, String> {
                withContext(NonCancellable) { released.await() }
                return Result.Success(Unit)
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
        assertFalse(model.state.value.loading)
        assertNull(model.state.value.sessionId)
    }

    @Test fun clearingTheOwnerCancelsAnUnfinishedSelection() = runTest {
        val projects = Projects().also { it.pending = CompletableDeferred() }
        val model = createChatRouteViewModel(readyService(), "project", projects, ::loadedSearch)
        val store = ViewModelStore()
        store.put("chat", model)
        model.resume()
        store.clear()
        projects.pending!!.complete(Unit)
        runCurrent()
        assertNull(model.state.value.sessionId)
        assertNull(projects.state.value.chat.sessionId)
    }

    @Test fun anUnexpectedSelectionFailureIsShownAndCanBeRetried() = runTest {
        val projects = Projects().apply { selectionFailure = IllegalStateException() }
        val model = createChatRouteViewModel(readyService(), "project", projects, ::loadedSearch)
        model.resume()
        assertEquals("Could not open the project.", model.state.value.error)
        assertFalse(model.state.value.loading)
        projects.selectionFailure = null
        model.resume()
        assertEquals("project", model.state.value.sessionId)
        assertNull(model.state.value.error)
    }

}
