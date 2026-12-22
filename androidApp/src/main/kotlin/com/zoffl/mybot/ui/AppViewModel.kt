package com.zoffl.mybot.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.stateful.permissions.AppPermissions
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.readiness.SetupReadiness
import com.zoffl.mybot.stateful.readiness.SetupStatus
import com.zoffl.mybot.stateful.readiness.hasIncompleteSetup
import com.zoffl.mybot.stateful.search.StoredWebSearch
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.stateful
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

sealed interface AppUiState {
    data object SetupRequired : AppUiState
    data object Ready : AppUiState
}

private fun appUiState(setup: SetupStatus): AppUiState =
    if (!setup.hasIncompleteSetup()) AppUiState.Ready else AppUiState.SetupRequired

class AppViewModel(
    readiness: SetupReadiness,
    settings: StoredWebSearch,
    permissions: AppPermissions,
    projects: ProjectChats,
) : ViewModel() {
    private val stateful: Stateful<AppUiState> = stateful(
        scope = viewModelScope,
        initial = appUiState(readiness.state.value),
        reduce = { appUiState(it) },
        combined = readiness.state,
    )
    val state: StateFlow<AppUiState> = stateful.state

    init {
        permissions.initialize()
        viewModelScope.launch { settings.load().handleFailure { } }
        viewModelScope.launch { projects.initialize().handleFailure { } }
    }
}
