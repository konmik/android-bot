package com.zoffl.mybot.ui

import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ChatState
import com.zoffl.mybot.settings.AvailableModel
import com.zoffl.mybot.settings.CredentialKind
import com.zoffl.mybot.settings.CredentialStatus
import com.zoffl.mybot.settings.ModelProvider
import com.zoffl.mybot.settings.ProviderAuthState
import com.zoffl.mybot.settings.ProviderCatalog
import com.zoffl.mybot.settings.ProviderMethod
import com.zoffl.mybot.ui.settings.SettingsUiState
import com.zoffl.mybot.ui.settings.providers.ProviderRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppStateServiceTest {
    private val model = AvailableModel("provider", "model", "Model")
    private val catalog = ProviderCatalog(
        providers = listOf(ModelProvider("provider", "Provider", true, emptyList(), null)),
        models = listOf(model), defaultModel = model.ref,
    )

    @Test
    fun sharedUpdatesPreserveOldSnapshotsAndUnrelatedData() {
        val service = AppStateService(AppState(appName = "MyBot"))
        val original = service.state.value
        service.update { it.copy(changingProject = true) }
        service.update { it.copy(notice = "Could not open project.") }

        assertFalse(original.changingProject)
        assertNull(original.notice)
        assertTrue(service.state.value.changingProject)
        assertEquals("Could not open project.", service.state.value.notice)
        assertEquals("MyBot", service.state.value.appName)
    }

    @Test
    fun separateContainersDoNotShareGlobalUiState() {
        val first = AppStateService()
        val second = AppStateService()
        first.update { it.copy(changingProject = true, settingsSaving = true) }

        assertFalse(second.state.value.changingProject)
        assertFalse(second.state.value.settingsSaving)
    }

    @Test
    fun filteredQueriesRetainTheAuthenticatedDefaultFromTheCompleteDisplayCatalog() {
        val service = AppStateService()
        service.showCatalog(catalog)
        service.showCatalog(catalog.copy(models = emptyList(), displayModels = listOf(model)))

        assertEquals(ModelReadiness.Ready, service.state.value.modelReadiness)
        assertTrue(service.state.value.settingsCatalog!!.models.isEmpty())
    }

    @Test
    fun releasingTheSettingsCatalogKeepsSetupReadiness() {
        val service = AppStateService(AppState(deviceControlConnected = true,
            credentialStatus = CredentialStatus.Stored(CredentialKind.Pin)))
        service.showCatalog(catalog)
        service.update { it.copy(settingsCatalog = null, settingsSaving = false) }

        assertTrue(service.state.value.readiness.ready)
        assertNull(service.state.value.settingsCatalog)
        assertEquals(catalog, service.state.value.providerCatalog)
    }

    @Test
    fun providerUpdatesAreCoherentAndDoNotReopenReleasedSettings() {
        val service = AppStateService()
        val auth = ProviderAuthState(running = true)
        service.publishProviders(catalog, "Disconnected", auth)

        assertEquals(catalog, service.state.value.providerCatalog)
        assertEquals(auth, service.state.value.providerAuth)
        assertFalse(service.state.value.readiness.model)
        assertNull(service.state.value.settingsCatalog)
        service.publishProviders(catalog, null, ProviderAuthState())
        assertTrue(service.state.value.readiness.model)
    }

    @Test
    fun removingASetupProviderOrMethodClosesTheSetupRouteWithTheCatalogUpdate() {
        val method = ProviderMethod("api_key", "Key", "", false)
        val provider = catalog.providers.single().copy(methods = listOf(method))
        val loaded = catalog.copy(providers = listOf(provider))
        val parent = ProviderRoute.Selection(method.id)
        val route = ProviderRoute.Setup(provider.id, method.id, parent)
        val updates = listOf(
            loaded.copy(providers = emptyList()),
            loaded.copy(providers = listOf(provider.copy(methods = emptyList()))),
        )
        for (updated in updates) {
            val service = AppStateService(AppState(settingsCatalog = loaded, settings = SettingsUiState(providerRoute = route)))
            service.showCatalog(loaded)
            assertEquals(route, service.state.value.settings.providerRoute)

            service.publishCatalog(updated)

            assertEquals(updated, service.state.value.settingsCatalog)
            assertEquals(parent, service.state.value.settings.providerRoute)
        }
    }

    @Test
    fun aRestoredSetupRouteIsCheckedWhenItsCatalogBecomesAvailable() {
        val parent = ProviderRoute.Selection("api_key")
        val route = ProviderRoute.Setup("removed", "api_key", parent)
        val service = AppStateService(AppState(settings = SettingsUiState(providerRoute = route)))
        assertEquals(route, service.state.value.settings.providerRoute)

        service.showCatalog(catalog)

        assertEquals(parent, service.state.value.settings.providerRoute)
        service.update { it.copy(settings = it.settings.copy(providerRoute = route)) }
        assertEquals(parent, service.state.value.settings.providerRoute)
    }

    @Test
    fun chatActivityUpdatesTheBackupGate() {
        val service = AppStateService()
        service.update { it.copy(chat = ChatState(phase = ChatPhase.Responding)) }
        assertTrue(service.state.value.actionsRunning)
        service.update { it.copy(chat = ChatState(phase = ChatPhase.Ready)) }
        assertFalse(service.state.value.actionsRunning)
    }
    @Test
    fun sessionRestartClearsStaleReadinessAndUiGatesButKeepsAppMetadata() {
        val service = AppStateService(AppState(appName = "MyBot", appVersion = "1.0",
            chat = ChatState(phase = ChatPhase.Responding), changingProject = true, settingsSaving = true))
        service.showCatalog(catalog)
        service.resetSession()

        val reset = service.state.value
        assertEquals(ModelReadiness.Loading, reset.modelReadiness)
        assertEquals(ChatState(), reset.chat)
        assertNull(reset.providerCatalog)
        assertNull(reset.settingsCatalog)
        assertFalse(reset.changingProject)
        assertFalse(reset.settingsSaving)
        assertEquals("MyBot", reset.appName)
        assertEquals("1.0", reset.appVersion)
    }

}
