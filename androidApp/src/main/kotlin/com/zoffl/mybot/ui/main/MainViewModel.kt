package com.zoffl.mybot.ui.main

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.device.DeviceControlState
import com.zoffl.mybot.projects.ProjectsState
import com.zoffl.mybot.readiness.Readiness
import com.zoffl.mybot.readiness.SetupReadiness
import com.zoffl.mybot.readiness.setupReadiness
import com.zoffl.mybot.result.handleFailure
import com.zoffl.mybot.search.WebSearch
import com.zoffl.mybot.settings.CredentialStatus
import com.zoffl.mybot.settings.ProviderSessionState
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class MainUiState(
    val projects: ProjectsState,
    val readiness: SetupReadiness,
    val providerError: String? = null,
    val searchError: String? = null,
) {
    val showSearchSetup: Boolean get() = readiness.search == Readiness.NotSetUp
}

class MainViewModel(
    projects: StateFlow<ProjectsState>,
    providers: StateFlow<ProviderSessionState>,
    device: StateFlow<DeviceControlState>,
    credentials: StateFlow<CredentialStatus>,
    settings: WebSearch,
) : ViewModel() {
    val state = combine(projects, providers, device, credentials, settings.state) { list, provider, control, credential, search ->
        MainUiState(list, setupReadiness(provider, control, credential, search), provider.error, search.error)
    }.stateIn(viewModelScope, SharingStarted.Eagerly,
        MainUiState(projects.value, setupReadiness(providers.value, device.value, credentials.value, settings.state.value),
            providers.value.error, settings.state.value.error))

    init {
        viewModelScope.launch { settings.load().handleFailure { } }
    }
}
