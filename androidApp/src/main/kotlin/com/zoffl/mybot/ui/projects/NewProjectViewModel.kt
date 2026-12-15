package com.zoffl.mybot.ui.projects

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.readiness.SetupReadiness
import com.zoffl.mybot.stateful.readiness.SetupReady
import com.zoffl.mybot.stateful.readiness.SetupStatus
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.map
import com.zoffl.mybot.util.stateful
import kotlinx.coroutines.flow.StateFlow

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
    private val stateful: Stateful<NewProjectUiState> = stateful(
        scope = viewModelScope,
        initial = newProjectState(readiness.state.value),
        reduce = { newProjectState(it) },
        combined = readiness.state,
    )
    val state: StateFlow<NewProjectUiState> = stateful.state

    suspend fun create(name: String, folder: String): Result<String, String> {
        if (name.isBlank() || folder.isBlank()) return Result.Failure("")
        return captureResult({ it.message ?: "Could not create the project." }) {
            projects.create(name, folder)
        }.flatMap { it }.map { it.folder }
    }
}
