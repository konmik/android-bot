package com.zoffl.mybot.ui.chat

import com.zoffl.mybot.readiness.Readiness
import kotlin.test.assertIs
import com.zoffl.mybot.device.DeviceControlState
import com.zoffl.mybot.search.SearchSetupState
import com.zoffl.mybot.search.SearchSettings
import com.zoffl.mybot.settings.ScreenCredentialState
import com.zoffl.mybot.ui.readyProvider
import com.zoffl.mybot.ui.readySearch

import com.zoffl.mybot.ui.createChatRouteViewModel
import com.zoffl.mybot.ui.TestComponentState
import com.zoffl.mybot.ui.TestComponents
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.chat.ChatProjects
import com.zoffl.mybot.projects.ProjectSessionsState
import com.zoffl.mybot.chat.ChatState
import com.zoffl.mybot.settings.CredentialKind
import com.zoffl.mybot.settings.CredentialStatus
import com.zoffl.mybot.search.SearchPreferences
import com.zoffl.mybot.search.WebSearch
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
        override val state = MutableStateFlow(ProjectSessionsState())
        val selections = mutableListOf<String?>()
        var pending: CompletableDeferred<Unit>? = null
        var clears = 0
        override suspend fun select(projectId: String?): Result<Unit, String> {
            selections += projectId
            pending?.await()
            state.value = ProjectSessionsState(chat = ChatState(sessionId = projectId ?: "open-chat"))
            return Result.Success(Unit)
        }
        override suspend fun clear(): Result<Unit, String> { clears++; state.value = ProjectSessionsState(chat = ChatState(sessionId = "cleared")); return Result.Success(Unit) }
    }

    @Test fun restoredChatLoadsPersistedSearchWithoutOpeningTheHomeScreen() = runTest {
        val service = readyService()
        service.update { it.copy(searchSettings = Readiness.Loading) }
        File(directory.root, "search.json").writeText("""{"engines":["fixture"],"defaultEngine":"fixture"}""")
        val search = WebSearch(directory.root, UnconfinedTestDispatcher(testScheduler), { mapOf("fixture" to "Fixture") }) {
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

    @Test fun removingDefaultSearchClosesChatAndBlocksClearingIt() = runTest {
        val service = readyService()
        val projects = Projects()
        val model = createChatRouteViewModel(service, "project", projects, ::loadedSearch)
        model.resume()
        service.update { it.copy(searchSettings = Readiness.Partial(SearchSetupState(SearchSettings()))) }
        runCurrent()
        model.clear()
        assertTrue(model.state.value.setupRequired)
        assertEquals(0, projects.clears)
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

    @Test fun clearIsOwnedByTheChatAndUpdatesItsSession() {
        val projects = Projects()
        val model = createChatRouteViewModel(readyService(), null, projects, ::loadedSearch)
        model.resume()
        model.clear()
        assertEquals(1, projects.clears)
        assertEquals("cleared", model.state.value.sessionId)
        assertFalse(model.state.value.loading)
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

    @Test fun reselectionRetainsTheComposerSessionAndBlocksClearUntilItCompletes() = runTest {
        val projects = Projects()
        val model = createChatRouteViewModel(readyService(), "project", projects, ::loadedSearch)
        model.resume()
        projects.pending = CompletableDeferred()
        model.resume()
        assertEquals("project", model.state.value.sessionId)
        assertTrue(model.state.value.loading)
        model.clear()
        assertEquals(0, projects.clears)
        projects.pending!!.complete(Unit)
        runCurrent()
        assertFalse(model.state.value.loading)
        model.clear()
        assertEquals(1, projects.clears)
    }

    @Test fun readinessLossCannotBeOverwrittenByANonCooperativeSelection() = runTest {
        val released = CompletableDeferred<Unit>()
        val projects = object : ChatProjects {
            override val state = MutableStateFlow(ProjectSessionsState())
            override suspend fun select(projectId: String?): Result<Unit, String> {
                withContext(NonCancellable) { released.await() }
                return Result.Success(Unit)
            }
            override suspend fun clear(): Result<Unit, String> = Result.Success(Unit)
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

}
