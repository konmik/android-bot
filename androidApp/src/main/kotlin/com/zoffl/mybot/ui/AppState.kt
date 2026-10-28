package com.zoffl.mybot.ui

import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ChatState
import com.zoffl.mybot.projects.ProjectsState
import com.zoffl.mybot.settings.CredentialStatus
import com.zoffl.mybot.settings.ProviderCatalog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class ModelReadiness { Loading, Unavailable, Ready }

internal val ProviderCatalog.modelReadiness: ModelReadiness
    get() = if (authenticatedDefaultModel != null) ModelReadiness.Ready else ModelReadiness.Unavailable

data class AppState(
    val searchSettings: com.zoffl.mybot.search.SearchPreferences = com.zoffl.mybot.search.SearchPreferences(),
    val chat: ChatState = ChatState(),
    val projects: ProjectsState = ProjectsState(),
    val providerCatalog: ProviderCatalog? = null,
    val providerFailure: String? = null,
    val deviceControlConnected: Boolean = false,
    val credentialStatus: CredentialStatus = CredentialStatus.Missing,
    val appName: String = "Assistant",
    val appVersion: String? = null,
    val modelReadiness: ModelReadiness = providerCatalog?.modelReadiness ?: ModelReadiness.Loading,
) {
    val readiness: SetupReadiness
        get() = setupReadiness(modelReadiness == ModelReadiness.Ready && providerFailure == null,
            deviceControlConnected, credentialStatus)
    val actionsRunning: Boolean
        get() = chat.phase == ChatPhase.Starting || chat.phase == ChatPhase.Responding
}

class AppStateService(initial: AppState = AppState()) {
    private val mutableState = MutableStateFlow(initial)
    val state = mutableState.asStateFlow()

    fun update(transform: (AppState) -> AppState) = mutableState.update(transform)

    fun resetSession() = update {
        it.copy(chat = ChatState(), projects = ProjectsState(), providerCatalog = null,
            providerFailure = null, modelReadiness = ModelReadiness.Loading)
    }

    fun publishCatalog(catalog: ProviderCatalog) = update { current ->
        current.copy(providerCatalog = catalog, providerFailure = null, modelReadiness = catalog.modelReadiness)
    }

    fun publishProviders(catalog: ProviderCatalog?, failure: String?) = update { current ->
        current.copy(providerCatalog = catalog, providerFailure = failure,
            modelReadiness = catalog?.modelReadiness ?: current.modelReadiness)
    }

}
