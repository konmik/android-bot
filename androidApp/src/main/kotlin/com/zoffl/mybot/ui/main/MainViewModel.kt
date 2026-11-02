package com.zoffl.mybot.ui.main

import com.zoffl.mybot.stateful.readiness.SetupReadiness
import com.zoffl.mybot.stateful.projects.StoredProjectRepository
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.stateful.projects.ProjectsState
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.readiness.SetupPartial
import com.zoffl.mybot.stateful.readiness.SetupStatus
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.stateful.search.StoredWebSearch
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class MainUiState(val projects: ProjectsState, val setup: SetupStatus) {
    val loading: Boolean get() = setup is SetupPartial && with(setup) {
        listOf(provider, device, credential, search).any { it == Readiness.Loading }
    }
}

private fun mainState(projects: ProjectsState, setup: SetupStatus): MainUiState = MainUiState(projects, setup)

class MainViewModel(
    projects: StoredProjectRepository,
    readiness: SetupReadiness,
    settings: StoredWebSearch,
) : ViewModel() {
    val state = combine(projects.state, readiness.state, ::mainState)
        .stateIn(viewModelScope, SharingStarted.Eagerly,
            mainState(projects.state.value, readiness.state.value))

    init {
        viewModelScope.launch { settings.load().handleFailure { } }
    }
}
