package com.zoffl.mybot

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import com.zoffl.mybot.chat.ChatState
import com.zoffl.mybot.projects.ProjectsState
import com.zoffl.mybot.projects.ProjectSessionsState
import com.zoffl.mybot.settings.ProviderCatalog
import com.zoffl.mybot.settings.ProviderSessionState
import com.zoffl.mybot.settings.CredentialStatus
import com.zoffl.mybot.device.DeviceControlState
import com.zoffl.mybot.search.SearchPreferences
import com.zoffl.mybot.result.Result
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update


enum class FixtureModelReadiness { Loading, Unavailable, Ready }

data class TestComponentState(
    val searchSettings: SearchPreferences = SearchPreferences(),
    val chat: ChatState = ChatState(),
    val projects: ProjectsState = ProjectsState(),
    val providerCatalog: ProviderCatalog? = null,
    val providerFailure: String? = null,
    val deviceControlConnected: Boolean = false,
    val credentialStatus: CredentialStatus = CredentialStatus.Missing,
    val appVersion: String? = null,
    val modelReadiness: FixtureModelReadiness = providerCatalog?.let {
        if (it.authenticatedDefaultModel != null) FixtureModelReadiness.Ready else FixtureModelReadiness.Unavailable
    } ?: FixtureModelReadiness.Loading,
)

class TestComponents(initial: TestComponentState = TestComponentState()) {
    val state = MutableStateFlow(initial)
    val providers = MutableStateFlow(providerState(initial))
    val device = MutableStateFlow(DeviceControlState(connected = initial.deviceControlConnected))
    val credentials = MutableStateFlow(initial.credentialStatus)
    val search = MutableStateFlow(initial.searchSettings)
    val sessions = MutableStateFlow(ProjectSessionsState(chat = initial.chat, projects = initial.projects))
    val projects = MutableStateFlow(initial.projects)

    private fun providerState(value: TestComponentState) = ProviderSessionState(
        catalog = value.providerCatalog ?: authenticatedModelCatalog().takeIf { value.modelReadiness == FixtureModelReadiness.Ready },
        loading = value.modelReadiness == FixtureModelReadiness.Loading,
        error = value.providerFailure,
    )

    fun update(transform: (TestComponentState) -> TestComponentState) {
        state.update(transform)
        val current = state.value
        providers.value = providerState(current)
        device.value = DeviceControlState(connected = current.deviceControlConnected)
        credentials.value = current.credentialStatus
        search.value = current.searchSettings
        sessions.value = ProjectSessionsState(chat = current.chat, projects = current.projects)
        projects.value = current.projects
    }

    fun publishCatalog(catalog: ProviderCatalog) = update {
        it.copy(providerCatalog = catalog, providerFailure = null,
            modelReadiness = if (catalog.authenticatedDefaultModel != null) FixtureModelReadiness.Ready else FixtureModelReadiness.Unavailable)
    }

    fun initializeProviders(result: Result<ProviderCatalog, String>) {
        if (state.value.modelReadiness != FixtureModelReadiness.Loading) return
        when (result) {
            is Result.Success -> publishCatalog(result.value)
            is Result.Failure -> update { it.copy(providerFailure = result.error, modelReadiness = FixtureModelReadiness.Unavailable) }
        }
    }
}

class ComponentFixtureViewModel(initial: TestComponentState) : ViewModel() {
    val service = TestComponents(initial)
    var previous = initial
}

@Composable
fun rememberComponents(inputs: TestComponentState): TestComponents {
    val fixture = viewModel<ComponentFixtureViewModel> { ComponentFixtureViewModel(inputs) }
    val service = fixture.service
    SideEffect {
        if (inputs != fixture.previous) service.update { current ->
            current.copy(chat = if (inputs.chat != fixture.previous.chat) inputs.chat else current.chat, projects = inputs.projects,
                providerCatalog = inputs.providerCatalog, providerFailure = inputs.providerFailure,
                deviceControlConnected = inputs.deviceControlConnected,
                credentialStatus = inputs.credentialStatus, appVersion = inputs.appVersion,
                modelReadiness = if (inputs.providerCatalog != fixture.previous.providerCatalog) inputs.modelReadiness else current.modelReadiness)
        }
        fixture.previous = inputs
    }
    return service
}
