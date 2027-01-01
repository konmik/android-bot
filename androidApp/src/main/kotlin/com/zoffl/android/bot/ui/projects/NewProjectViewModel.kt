package com.zoffl.android.bot.ui.projects

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.android.bot.R
import com.zoffl.android.bot.analytics.AppAnalytics
import com.zoffl.android.bot.analytics.CoreAppEvent
import com.zoffl.android.bot.stateful.projects.ProjectChats
import com.zoffl.android.bot.stateful.readiness.SetupReadiness
import com.zoffl.android.bot.stateful.readiness.SetupStatus
import com.zoffl.android.bot.stateful.readiness.hasIncompleteSetup
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.Stateful
import com.zoffl.android.bot.util.UiText
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.flatMap
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.log
import com.zoffl.android.bot.util.fold
import com.zoffl.android.bot.util.stateful
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow

sealed interface NewProjectUiState {
    data object SetupRequired : NewProjectUiState
    data object Ready : NewProjectUiState
}

private fun newProjectState(setup: SetupStatus): NewProjectUiState =
    if (!setup.hasIncompleteSetup()) NewProjectUiState.Ready else NewProjectUiState.SetupRequired

class NewProjectViewModel(
    private val readiness: SetupReadiness,
    private val projects: ProjectChats,
    private val analytics: AppAnalytics,
) : ViewModel() {
    private val stateful: Stateful<NewProjectUiState> = stateful(
        scope = viewModelScope,
        initial = newProjectState(readiness.state.value),
        reduce = { newProjectState(it) },
        combined = readiness.state,
    )
    val state: StateFlow<NewProjectUiState> = stateful.state

    suspend fun create(name: String, folder: String): Result<String, UiText?> {
        if (!canCreateProject(name, folder)) return Result.Failure(null)
        val result = createProjectRecord(name, folder)
        currentCoroutineContext().ensureActive()
        if (readiness.state.value.hasIncompleteSetup()) return Result.Failure(null)
        return result
    }

    private fun canCreateProject(name: String, folder: String): Boolean =
        name.isNotBlank() && folder.isNotBlank() && !readiness.state.value.hasIncompleteSetup()

    private suspend fun createProjectRecord(name: String, folder: String): Result<String, UiText?> =
        captureResult<Result<String, UiText?>, UiText?>({
            it.message?.let(UiText::Literal) ?: UiText.Resource(R.string.new_project_error_create)
        }) {
            projects.create(name, folder).fold(
                onSuccess = {
                    analytics.log(CoreAppEvent.BotCreated).handleFailure { error -> log { error } }
                    Result.Success(it.folder)
                },
                onFailure = { Result.Failure(UiText.Literal(it)) },
            )
        }.flatMap { it }
}
