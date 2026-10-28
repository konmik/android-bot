package com.zoffl.mybot.ui

import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ChatState
import com.zoffl.mybot.settings.AvailableModel
import com.zoffl.mybot.settings.CredentialKind
import com.zoffl.mybot.settings.CredentialStatus
import com.zoffl.mybot.settings.ModelProvider
import com.zoffl.mybot.settings.ProviderCatalog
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
        service.update { it.copy(deviceControlConnected = true) }
        service.update { it.copy(appVersion = "1.0") }

        assertFalse(original.deviceControlConnected)
        assertNull(original.appVersion)
        assertTrue(service.state.value.deviceControlConnected)
        assertEquals("1.0", service.state.value.appVersion)
        assertEquals("MyBot", service.state.value.appName)
    }

    @Test
    fun separateContainersDoNotShareGlobalUiState() {
        val first = AppStateService()
        val second = AppStateService()
        first.update { it.copy(deviceControlConnected = true) }

        assertFalse(second.state.value.deviceControlConnected)
    }

    @Test
    fun filteredQueriesRetainTheAuthenticatedDefaultFromTheCompleteDisplayCatalog() {
        val service = AppStateService()
        service.publishCatalog(catalog)
        service.publishCatalog(catalog.copy(models = emptyList(), displayModels = listOf(model)))

        assertEquals(ModelReadiness.Ready, service.state.value.modelReadiness)
        assertTrue(service.state.value.providerCatalog!!.models.isEmpty())
    }

    @Test
    fun providerUpdatesKeepReadinessCoherent() {
        val service = AppStateService()
        service.publishProviders(catalog, "Disconnected")

        assertEquals(catalog, service.state.value.providerCatalog)
        assertFalse(service.state.value.readiness.model)
        service.publishProviders(catalog, null)
        assertTrue(service.state.value.readiness.model)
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
    fun sessionRestartClearsSessionDataButKeepsAppMetadata() {
        val service = AppStateService(AppState(appName = "MyBot", appVersion = "1.0",
            chat = ChatState(phase = ChatPhase.Responding)))
        service.publishCatalog(catalog)
        service.resetSession()

        val reset = service.state.value
        assertEquals(ModelReadiness.Loading, reset.modelReadiness)
        assertEquals(ChatState(), reset.chat)
        assertNull(reset.providerCatalog)
        assertEquals("MyBot", reset.appName)
        assertEquals("1.0", reset.appVersion)
    }

}
