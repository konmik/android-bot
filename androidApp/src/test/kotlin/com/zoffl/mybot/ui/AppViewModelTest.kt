package com.zoffl.mybot.ui

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.settings.AvailableModel
import com.zoffl.mybot.settings.CredentialKind
import com.zoffl.mybot.settings.CredentialStatus
import com.zoffl.mybot.settings.ModelProvider
import com.zoffl.mybot.settings.ProviderCatalog
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Before
import org.junit.After
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.test.resetMain

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class AppViewModelTest {
    @Before
    fun setUp() { Dispatchers.setMain(UnconfinedTestDispatcher()) }

    @After
    fun tearDown() { Dispatchers.resetMain() }

    @Test
    fun projectCreationKeepsItsDialogUntilTheOperationFinishes() = runTest {
        val service = readyService()
        val navigation = AppViewModel(SavedStateHandle(), service)
        val model = com.zoffl.mybot.ui.projects.NewProjectViewModel(SavedStateHandle(), service)
        val created = CompletableDeferred<String>()
        val requests = mutableListOf<Pair<String, String>>()
        navigation.openNewProject()
        model.editProjectName("Project")
        model.editProjectFolder("project")
        model.create({ name, folder -> requests.add(name to folder); created.await() }, navigation::projectCreated)
        navigation.cancelNewProject()
        model.create({ _, _ -> error("Duplicate creation") }, navigation::projectCreated)
        assertTrue(navigation.state.value.newProject)
        assertEquals(listOf("Project" to "project"), requests)
        created.complete("created")
        runCurrent()
        assertFalse(navigation.state.value.newProject)
        assertEquals(Destination.Chat("created"), navigation.state.value.openedChat)
        assertFalse(service.state.value.changingProject)
    }

    private fun readyService(): AppStateService {
        val model = AvailableModel("test", "model", "Model")
        return AppStateService(AppState(
            providerCatalog = ProviderCatalog(
                providers = listOf(ModelProvider("test", "Test", true, emptyList(), null)),
                models = listOf(model), defaultModel = model.ref,
            ),
            credentialStatus = CredentialStatus.Stored(CredentialKind.Pin), deviceControlConnected = true,
        ))
    }

    @Test
    fun projectDraftSurvivesViewModelRecreation() {
        val saved = SavedStateHandle()
        val model = com.zoffl.mybot.ui.projects.NewProjectViewModel(saved, readyService())
        model.editProjectName("First project")
        model.editProjectFolder("first")
        val restored = com.zoffl.mybot.ui.projects.NewProjectViewModel(saved, readyService())
        assertEquals("First project", restored.state.value.projectName)
        assertEquals("first", restored.state.value.projectFolder)
        assertTrue(restored.state.value.canCreateProject)
    }

    @Test
    fun projectFailureKeepsDraftAndRetryOpensOnlyOneProject() = runTest {
        val service = readyService()
        val model = com.zoffl.mybot.ui.projects.NewProjectViewModel(SavedStateHandle(), service)
        val opening = CompletableDeferred<String>()
        var calls = 0
        var destination: Destination.Chat? = null
        model.editProjectName("First")
        model.editProjectFolder("first")
        model.create({ _, _ -> calls++; opening.await() }) { destination = it }
        model.create({ _, _ -> calls++; "duplicate" }) { destination = it }
        runCurrent()
        assertEquals(1, calls)
        assertTrue(service.state.value.changingProject)
        opening.completeExceptionally(IllegalStateException("Folder exists"))
        runCurrent()
        assertEquals("Folder exists", model.state.value.projectError)
        assertEquals("First", model.state.value.projectName)
        assertNull(destination)
        assertFalse(service.state.value.changingProject)
        model.create({ _, _ -> "first" }) { destination = it }
        runCurrent()
        assertEquals(Destination.Chat("first"), destination)
        assertNull(model.state.value.projectError)
        assertEquals("", model.state.value.projectName)
    }

    @Test
    fun readinessLossCancelsCreationEvenWhenReadinessReturnsBeforeCompletion() = runTest {
        val service = readyService()
        val model = com.zoffl.mybot.ui.projects.NewProjectViewModel(SavedStateHandle(), service)
        val pending = CompletableDeferred<String>()
        var cancelled = false
        var destination: Destination.Chat? = null
        model.editProjectName("First")
        model.editProjectFolder("first")
        model.create({ _, _ ->
            try { pending.await() }
            finally { cancelled = true }
        }) { destination = it }
        runCurrent()
        assertTrue(service.state.value.changingProject)
        service.update { it.copy(deviceControlConnected = false) }
        runCurrent()
        service.update { it.copy(deviceControlConnected = true) }
        pending.complete("late")
        runCurrent()
        assertTrue(cancelled)
        assertNull(destination)
        assertEquals("First", model.state.value.projectName)
        assertEquals("first", model.state.value.projectFolder)
        assertFalse(service.state.value.changingProject)
    }

    @Test
    fun readinessLossCancelsOpeningAndReleasesTheGlobalGate() = runTest {
        val service = readyService()
        val model = AppViewModel(SavedStateHandle(), service)
        val opening = CompletableDeferred<Destination.Chat>()
        model.changeProject( { opening.await() })
        runCurrent()
        service.update { it.copy(credentialStatus = CredentialStatus.Missing) }
        model.readinessChanged(false)
        runCurrent()
        opening.complete(Destination.Chat("late"))
        runCurrent()
        assertNull(model.state.value.openedChat)
        assertFalse(service.state.value.changingProject)
    }

    @Test
    fun completedOpeningRemainsAvailableUntilTheCurrentUiConsumesIt() = runTest {
        val model = AppViewModel(SavedStateHandle(), readyService())
        val opening = CompletableDeferred<Destination.Chat>()
        model.changeProject { opening.await() }
        runCurrent()
        val destination = Destination.Chat("created")
        opening.complete(destination)
        runCurrent()
        assertEquals(destination, model.state.value.openedChat)
        model.consumeOpenedChat(Destination.Chat("other"))
        assertEquals(destination, model.state.value.openedChat)
        model.consumeOpenedChat(destination)
        assertNull(model.state.value.openedChat)
    }

    @Test
    fun notificationOpeningSupersedesAnUnconsumedManualDestination() = runTest {
        val model = AppViewModel(SavedStateHandle(), readyService())
        model.changeProject { Destination.Chat("manual") }
        runCurrent()
        assertEquals(Destination.Chat("manual"), model.state.value.openedChat)
        model.openChatRequest(ChatNavigationRequest("request", "notification")) {}
        runCurrent()
        assertEquals(RequestedChat("request", Destination.Chat("notification")), model.state.value.requestedChat)
        assertNull(model.state.value.openedChat)
    }

    @Test
    fun failedNotificationOpeningReturnsHomeAndCanBeRetried() = runTest {
        val service = readyService()
        val model = AppViewModel(SavedStateHandle(), service)
        val request = ChatNavigationRequest("request", "missing")
        model.openChatRequest(request) { error("Missing project") }
        runCurrent()
        assertEquals(RequestedChat("request", Destination.Main()), model.state.value.requestedChat)
        assertEquals("Missing project", service.state.value.notice)
        assertFalse(service.state.value.changingProject)
        model.consumeRequestedChat(model.state.value.requestedChat!!)
        model.openChatRequest(request) {}
        runCurrent()
        assertEquals(RequestedChat("request", Destination.Chat("missing")), model.state.value.requestedChat)
        assertNull(service.state.value.notice)
    }

    @Test
    fun queuedNotificationDoesNotOpenAfterReadinessDisappears() = runTest {
        val service = readyService()
        val model = AppViewModel(SavedStateHandle(), service)
        service.update { it.copy(changingProject = true) }
        var selected = false
        model.openChatRequest(ChatNavigationRequest("request", "one")) { selected = true }
        runCurrent()
        service.update { it.copy(changingProject = false, deviceControlConnected = false) }
        runCurrent()
        assertNull(model.state.value.requestedChat)
        assertFalse(selected)
    }

    @Test
    fun notificationOpeningSurvivesTheCallerAndDoesNotRepeatUntilConsumed() = runTest {
        val model = AppViewModel(SavedStateHandle(), readyService())
        val opening = CompletableDeferred<Unit>()
        val request = ChatNavigationRequest("request", "one")
        var calls = 0
        val caller = launch {
            model.openChatRequest(request) { calls++; opening.await() }
            kotlinx.coroutines.awaitCancellation()
        }
        runCurrent()
        caller.cancel()
        model.openChatRequest(request) { calls++ }
        opening.complete(Unit)
        runCurrent()
        assertEquals(1, calls)
        val result = RequestedChat("request", Destination.Chat("one"))
        assertEquals(result, model.state.value.requestedChat)
        model.openChatRequest(request) { calls++ }
        runCurrent()
        assertEquals(1, calls)
        model.consumeRequestedChat(result)
        assertNull(model.state.value.requestedChat)
    }

    @Test
    fun providerLoadingSurvivesTheCallerAndSharesOnePendingLoad() = runTest {
        val service = AppStateService()
        val model = ProviderCatalogViewModel(service)
        val catalog = CompletableDeferred<ProviderCatalog>()
        var calls = 0
        val caller = launch {
            model.loadProviders { calls++; catalog.await() }
            kotlinx.coroutines.awaitCancellation()
        }
        runCurrent()
        caller.cancel()
        model.loadProviders { calls++; catalog.await() }
        val loaded = ProviderCatalog(emptyList(), emptyList(), null)
        catalog.complete(loaded)
        runCurrent()
        assertEquals(1, calls)
        assertEquals(loaded, service.state.value.providerCatalog)
    }

    @Test
    fun aNewNotificationReplacesThePreviousUnconsumedResult() = runTest {
        val service = readyService()
        val model = AppViewModel(SavedStateHandle(), service)
        model.openChatRequest(ChatNavigationRequest("first", "one")) {}
        runCurrent()
        assertEquals(RequestedChat("first", Destination.Chat("one")), model.state.value.requestedChat)
        val opening = CompletableDeferred<Unit>()
        model.openChatRequest(ChatNavigationRequest("second", "two")) { opening.await() }
        runCurrent()
        assertNull(model.state.value.requestedChat)
        opening.complete(Unit)
        runCurrent()
        assertEquals(RequestedChat("second", Destination.Chat("two")), model.state.value.requestedChat)
        assertFalse(service.state.value.changingProject)
    }

    @Test
    fun readinessLossCancelsNotificationOpeningAndAllowsRetry() = runTest {
        val service = readyService()
        val model = AppViewModel(SavedStateHandle(), service)
        val opening = CompletableDeferred<Unit>()
        val request = ChatNavigationRequest("request", "one")
        model.openChatRequest(request) { opening.await() }
        runCurrent()
        service.update { it.copy(deviceControlConnected = false) }
        model.readinessChanged(false)
        runCurrent()
        opening.complete(Unit)
        runCurrent()
        assertNull(model.state.value.requestedChat)
        assertFalse(service.state.value.changingProject)
        service.update { it.copy(deviceControlConnected = true) }
        model.openChatRequest(request) {}
        runCurrent()
        assertEquals(RequestedChat("request", Destination.Chat("one")), model.state.value.requestedChat)
    }
}
