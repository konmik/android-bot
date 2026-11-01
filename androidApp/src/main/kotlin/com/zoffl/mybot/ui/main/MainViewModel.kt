package com.zoffl.mybot.ui.main

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.device.DeviceState
import com.zoffl.mybot.projects.ProjectsState
import com.zoffl.mybot.readiness.Readiness
import com.zoffl.mybot.readiness.SetupPartial
import com.zoffl.mybot.readiness.SetupStatus
import com.zoffl.mybot.readiness.setupReadiness
import com.zoffl.mybot.result.handleFailure
import com.zoffl.mybot.search.SearchState
import com.zoffl.mybot.search.WebSearch
import com.zoffl.mybot.settings.CredentialStatus
import com.zoffl.mybot.settings.ProviderState
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class MainUiState(val projects: ProjectsState, val setup: SetupStatus) {
    val loading: Boolean get() = setup is SetupPartial && with(setup) {
        listOf(provider, device, credential, search).any { it == Readiness.Loading }
    }
}

private fun mainState(projects: ProjectsState, provider: ProviderState, device: DeviceState,
    credential: CredentialStatus, search: SearchState): MainUiState =
    MainUiState(projects, setupReadiness(provider, device, credential, search))

class MainViewModel(
    projects: StateFlow<ProjectsState>,
    providers: StateFlow<ProviderState>,
    device: StateFlow<DeviceState>,
    credentials: StateFlow<CredentialStatus>,
    settings: WebSearch,
) : ViewModel() {
    val state = combine(projects, providers, device, credentials, settings.state, ::mainState)
        .stateIn(viewModelScope, SharingStarted.Eagerly,
            mainState(projects.value, providers.value, device.value, credentials.value, settings.state.value))

    init {
        viewModelScope.launch { settings.load().handleFailure { } }
    }
}
