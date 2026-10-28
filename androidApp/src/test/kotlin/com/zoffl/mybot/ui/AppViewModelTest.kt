package com.zoffl.mybot.ui

import androidx.lifecycle.SavedStateHandle
import com.zoffl.mybot.settings.AvailableModel
import com.zoffl.mybot.settings.CredentialKind
import com.zoffl.mybot.settings.CredentialStatus
import com.zoffl.mybot.settings.ModelProvider
import com.zoffl.mybot.settings.ProviderCatalog
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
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
        val model = AppViewModel(saved, readyService())
        model.openNewProject()
        model.editProjectName("First project")
        model.editProjectFolder("first")

        val restored = AppViewModel(saved, readyService())
        assertEquals("First project", restored.state.value.projectName)
        assertEquals("first", restored.state.value.projectFolder)
        assertTrue(restored.state.value.newProject)
        assertTrue(restored.state.value.canCreateProject)
        restored.dismissNewProject()
        restored.openNewProject()
        assertEquals("", restored.state.value.projectName)
        assertEquals("", restored.state.value.projectFolder)
        assertFalse(restored.state.value.canCreateProject)
    }

    @Test
    fun projectFailureKeepsDraftAndRetryOpensOnlyOneProject() = runTest {
        val service = readyService()
        val model = AppViewModel(SavedStateHandle(), service)
        val opening = CompletableDeferred<Destination.Chat>()
        var calls = 0
        model.openNewProject()
        model.editProjectName("First")
        model.editProjectFolder("first")
        model.changeProject( { calls++; opening.await() })
        model.changeProject( { calls++; Destination.Chat("duplicate") })
        runCurrent()
        assertEquals(1, calls)
        assertTrue(service.state.value.changingProject)
        opening.completeExceptionally(IllegalStateException("Folder exists"))
        runCurrent()
        assertEquals("Folder exists", model.state.value.projectError)
        assertEquals("First", model.state.value.projectName)
        assertNull(model.state.value.openedChat)
        assertFalse(service.state.value.changingProject)

        model.changeProject( { Destination.Chat("first") })
        runCurrent()
        assertEquals(Destination.Chat("first"), model.state.value.openedChat)
        assertFalse(model.state.value.newProject)
        assertNull(model.state.value.projectError)
        assertEquals("", model.state.value.projectName)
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
        assertEquals(Destination.Chat("notification"),
            model.openChatRequest(ChatNavigationRequest("request", "notification")) {})
        assertNull(model.state.value.openedChat)
    }

    @Test
    fun failedNotificationOpeningReturnsHomeAndCanBeRetried() = runTest {
        val service = readyService()
        val model = AppViewModel(SavedStateHandle(), service)
        val request = ChatNavigationRequest("request", "missing")
        assertEquals(Destination.Main, model.openChatRequest( request) { error("Missing project") })
        assertEquals("Missing project", service.state.value.notice)
        assertFalse(service.state.value.changingProject)
        assertEquals(Destination.Chat("missing"), model.openChatRequest( request) {})
        assertNull(service.state.value.notice)
    }

    @Test
    fun queuedNotificationDoesNotOpenAfterReadinessDisappears() = runTest {
        val service = readyService()
        val model = AppViewModel(SavedStateHandle(), service)
        service.update { it.copy(changingProject = true) }
        var selected = false
        val result = async { model.openChatRequest( ChatNavigationRequest("request", "one")) { selected = true } }
        runCurrent()
        service.update { it.copy(changingProject = false, deviceControlConnected = false) }
        assertNull(result.await())
        assertFalse(selected)
    }
}
