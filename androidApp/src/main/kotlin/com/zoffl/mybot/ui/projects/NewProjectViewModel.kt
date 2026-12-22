package com.zoffl.mybot.ui.projects

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.R
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.readiness.SetupReadiness
import com.zoffl.mybot.stateful.readiness.SetupReady
import com.zoffl.mybot.stateful.readiness.SetupStatus
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.UiText
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.fold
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

    suspend fun create(name: String, folder: String): Result<String, UiText> {
        if (name.isBlank() || folder.isBlank()) return Result.Failure(UiText.Literal(""))
        return captureResult({ it.message?.let(UiText::Literal) ?: UiText.Resource(R.string.new_project_error_create) }) {
            projects.create(name, folder).fold(
                onSuccess = { Result.Success(it.folder) },
                onFailure = { Result.Failure(UiText.Literal(it)) },
            )
        }.flatMap { it }
    }
}
