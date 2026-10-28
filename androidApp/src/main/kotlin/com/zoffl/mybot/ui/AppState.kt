package com.zoffl.mybot.ui

import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ChatState
import com.zoffl.mybot.ui.settings.providers.ProviderRoute
import com.zoffl.mybot.projects.ProjectsState
import com.zoffl.mybot.settings.CredentialStatus
import com.zoffl.mybot.settings.ProviderAuthState
import com.zoffl.mybot.settings.ProviderCatalog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class ModelReadiness { Loading, Unavailable, Ready }

internal val ProviderCatalog.modelReadiness: ModelReadiness
    get() = if (authenticatedDefaultModel != null) ModelReadiness.Ready else ModelReadiness.Unavailable

data class AppState(
    val searchSettings: com.zoffl.mybot.search.SearchPreferences = com.zoffl.mybot.search.SearchPreferences(),
    val settings: com.zoffl.mybot.ui.settings.SettingsUiState = com.zoffl.mybot.ui.settings.SettingsUiState(),
    val chat: ChatState = ChatState(),
    val projects: ProjectsState = ProjectsState(),
    val providerCatalog: ProviderCatalog? = null,
    val providerFailure: String? = null,
    val providerAuth: ProviderAuthState = ProviderAuthState(),
    val deviceControlConnected: Boolean = false,
    val credentialStatus: CredentialStatus = CredentialStatus.Missing,
    val appName: String = "Assistant",
    val appVersion: String? = null,
    val notice: String? = null,
    val changingProject: Boolean = false,
    val settingsSaving: Boolean = false,
    val settingsCatalog: ProviderCatalog? = null,
    val modelReadiness: ModelReadiness = providerCatalog?.modelReadiness ?: ModelReadiness.Loading,
) {
    val readiness: SetupReadiness
        get() = setupReadiness(modelReadiness == ModelReadiness.Ready && providerFailure == null,
            deviceControlConnected, credentialStatus)
    val actionsRunning: Boolean
        get() = chat.phase == ChatPhase.Starting || chat.phase == ChatPhase.Responding
}

class AppStateService(initial: AppState = AppState()) {
    private val mutableState = MutableStateFlow(initial.withAvailableProviderSetup())
    val state = mutableState.asStateFlow()

    fun update(transform: (AppState) -> AppState) = mutableState.update { transform(it).withAvailableProviderSetup() }

    fun resetSession() = update {
        it.copy(chat = ChatState(), projects = ProjectsState(), providerCatalog = null,
            providerFailure = null, providerAuth = ProviderAuthState(), modelReadiness = ModelReadiness.Loading,
            settingsCatalog = null, notice = null, changingProject = false, settingsSaving = false)
    }

    fun publishCatalog(catalog: ProviderCatalog) = update { current ->
        current.copy(providerCatalog = catalog, modelReadiness = catalog.modelReadiness,
            settingsCatalog = if (current.settingsCatalog != null) catalog else null)
    }

    fun publishProviders(catalog: ProviderCatalog?, failure: String?, auth: ProviderAuthState) = update { current ->
        current.copy(providerCatalog = catalog, providerFailure = failure, providerAuth = auth,
            modelReadiness = catalog?.modelReadiness ?: current.modelReadiness,
            settingsCatalog = if (current.settingsCatalog != null) catalog else null)
    }

    fun showCatalog(catalog: ProviderCatalog) = update {
        it.copy(providerCatalog = catalog, settingsCatalog = catalog, modelReadiness = catalog.modelReadiness)
    }
}

private fun AppState.withAvailableProviderSetup(): AppState {
    val route = settings.providerRoute as? ProviderRoute.Setup ?: return this
    val catalog = settingsCatalog ?: return this
    if (catalog.providers.any { provider -> provider.id == route.provider && provider.methods.any { it.id == route.method } }) return this
    return copy(settings = settings.copy(providerRoute = route.returnTo))
}
