package com.zoffl.mybot.ui

import androidx.lifecycle.SavedStateHandle
import com.zoffl.mybot.settings.AvailableModel
import com.zoffl.mybot.settings.CredentialKind
import com.zoffl.mybot.settings.CredentialStatus
import com.zoffl.mybot.settings.ModelProvider
import com.zoffl.mybot.settings.ProviderCatalog
import com.zoffl.mybot.ui.settings.SettingsPage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class AppViewModelTest {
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
    fun projectDraftAndSettingsPageSurviveViewModelRecreation() {
        val saved = SavedStateHandle()
        val model = AppViewModel(saved)
        model.openNewProject(readyService())
        model.editProjectName("First project")
        model.editProjectFolder("first")
        model.changeSettingsPage(SettingsPage.BackupConnection)

        val restored = AppViewModel(saved)
        assertEquals("First project", restored.state.projectName)
        assertEquals("first", restored.state.projectFolder)
        assertEquals(SettingsPage.BackupConnection, restored.state.settingsPage)
        assertTrue(restored.state.newProject)
        assertTrue(restored.state.canCreateProject)
        restored.dismissNewProject()
        restored.openNewProject(readyService())
        assertEquals("", restored.state.projectName)
        assertEquals("", restored.state.projectFolder)
        assertFalse(restored.state.canCreateProject)
    }

    @Test
    fun projectFailureKeepsDraftAndRetryOpensOnlyOneProject() = runTest {
        val service = readyService()
        val model = AppViewModel(SavedStateHandle())
        val opening = CompletableDeferred<Destination.Chat>()
        val opened = mutableListOf<Destination.Chat>()
        var calls = 0
        model.openNewProject(service)
        model.editProjectName("First")
        model.editProjectFolder("first")
        model.changeProject(this, service, { calls++; opening.await() }, opened::add)
        model.changeProject(this, service, { calls++; Destination.Chat("duplicate") }, opened::add)
        runCurrent()
        assertEquals(1, calls)
        assertTrue(service.state.value.changingProject)
        opening.completeExceptionally(IllegalStateException("Folder exists"))
        runCurrent()
        assertEquals("Folder exists", model.state.projectError)
        assertEquals("First", model.state.projectName)
        assertTrue(opened.isEmpty())
        assertFalse(service.state.value.changingProject)

        model.changeProject(this, service, { Destination.Chat("first") }, opened::add)
        runCurrent()
        assertEquals(listOf(Destination.Chat("first")), opened)
        assertFalse(model.state.newProject)
        assertNull(model.state.projectError)
        assertEquals("", model.state.projectName)
    }

    @Test
    fun readinessLossCancelsOpeningAndReleasesTheGlobalGate() = runTest {
        val service = readyService()
        val model = AppViewModel(SavedStateHandle())
        val opening = CompletableDeferred<Destination.Chat>()
        val opened = mutableListOf<Destination.Chat>()
        model.changeProject(this, service, { opening.await() }, opened::add)
        runCurrent()
        service.update { it.copy(credentialStatus = CredentialStatus.Missing) }
        model.readinessChanged(false)
        runCurrent()
        opening.complete(Destination.Chat("late"))
        runCurrent()
        assertTrue(opened.isEmpty())
        assertFalse(service.state.value.changingProject)
    }

    @Test
    fun failedNotificationOpeningReturnsHomeAndCanBeRetried() = runTest {
        val service = readyService()
        val model = AppViewModel(SavedStateHandle())
        val request = ChatNavigationRequest("request", "missing")
        assertEquals(Destination.Main, model.openChatRequest(service, request) { error("Missing project") })
        assertEquals("Missing project", service.state.value.notice)
        assertFalse(service.state.value.changingProject)
        assertEquals(Destination.Chat("missing"), model.openChatRequest(service, request) {})
        assertNull(service.state.value.notice)
    }

    @Test
    fun queuedNotificationDoesNotOpenAfterReadinessDisappears() = runTest {
        val service = readyService()
        val model = AppViewModel(SavedStateHandle())
        service.update { it.copy(changingProject = true) }
        var selected = false
        val result = async { model.openChatRequest(service, ChatNavigationRequest("request", "one")) { selected = true } }
        runCurrent()
        service.update { it.copy(changingProject = false, deviceControlConnected = false) }
        assertNull(result.await())
        assertFalse(selected)
    }
}
