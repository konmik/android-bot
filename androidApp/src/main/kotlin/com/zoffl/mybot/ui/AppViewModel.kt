package com.zoffl.mybot.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.stateful.permissions.AppPermissions
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.readiness.SetupReadiness
import com.zoffl.mybot.stateful.readiness.SetupReady
import com.zoffl.mybot.stateful.readiness.SetupStatus
import com.zoffl.mybot.stateful.search.StoredWebSearch
import com.zoffl.mybot.util.handleFailure
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

sealed interface AppUiState {
    data object SetupRequired : AppUiState
    data object Ready : AppUiState
}

private fun appUiState(setup: SetupStatus): AppUiState =
    if (setup is SetupReady) AppUiState.Ready else AppUiState.SetupRequired

class AppViewModel(
    readiness: SetupReadiness,
    settings: StoredWebSearch,
    permissions: AppPermissions,
    projects: ProjectChats,
) : ViewModel() {
    val state: StateFlow<AppUiState> = readiness.state
        .map(::appUiState)
        .stateIn(viewModelScope, SharingStarted.Eagerly, appUiState(readiness.state.value))

    init {
        permissions.initialize()
        viewModelScope.launch { settings.load().handleFailure { } }
        viewModelScope.launch { projects.initialize().handleFailure { } }
    }
}
