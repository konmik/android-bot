package com.zoffl.mybot.ui.projects

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.readiness.SetupReadiness
import com.zoffl.mybot.stateful.readiness.SetupReady
import com.zoffl.mybot.stateful.readiness.SetupStatus
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.map
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

sealed interface NewProjectUiState {
    data object SetupRequired : NewProjectUiState
    data object Ready : NewProjectUiState
}

private fun newProjectState(setup: SetupStatus): NewProjectUiState =
    if (setup is SetupReady) NewProjectUiState.Ready else NewProjectUiState.SetupRequired

class NewProjectViewModel(
    readiness: SetupReadiness,
    private val projects: ProjectChats,
) : ViewModel() {
    val state: StateFlow<NewProjectUiState> = readiness.state
        .map(::newProjectState)
        .stateIn(viewModelScope, SharingStarted.Eagerly, newProjectState(readiness.state.value))

    suspend fun create(name: String, folder: String): Result<String, String> {
        if (name.isBlank() || folder.isBlank()) return Result.Failure("")
        return captureResult({ it.message ?: "Could not create the project." }) {
            projects.create(name, folder)
        }.flatMap { it }.map { it.folder }
    }
}
