package com.zoffl.mybot.app.ui.projects

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.app.gateway.ProjectStorage
import com.zoffl.mybot.app.util.Result
import com.zoffl.mybot.app.util.Stateful
import com.zoffl.mybot.app.util.stateful
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch

sealed interface ProjectsState {
    data object Loading : ProjectsState
    data class Ready(
        val projects: List<String>,
        val creation: ProjectCreationState = ProjectCreationState.Idle,
    ) : ProjectsState
    data object Unavailable : ProjectsState
}

sealed interface ProjectCreationState {
    data object Idle : ProjectCreationState
    data object Creating : ProjectCreationState
    data object Created : ProjectCreationState
    data class Failed(val error: String) : ProjectCreationState
}

private val projectNameOrder = String.CASE_INSENSITIVE_ORDER.then(naturalOrder())

class ProjectsViewModel(private val storage: ProjectStorage) : ViewModel() {
    private val stateful: Stateful<ProjectsState> = stateful(
        scope = viewModelScope,
        initial = ProjectsState.Loading,
        reduce = { this },
        combined = emptyFlow<Unit>(),
    )
    val state: StateFlow<ProjectsState> = stateful.state

    init {
        viewModelScope.launch {
            val loaded = when (val projects = storage.listProjects()) {
                is Result.Success -> ProjectsState.Ready(projects.value.sortedWith(projectNameOrder))
                is Result.Failure -> {
                    Log.e("Projects", projects.error)
                    ProjectsState.Unavailable
                }
            }
            stateful.update { loaded }
        }
    }

    fun createProject(name: String) {
        var started = false
        stateful.update {
            if (this is ProjectsState.Ready && creation.canCreate()) {
                started = true
                copy(creation = ProjectCreationState.Creating)
            } else {
                started = false
                this
            }
        }
        if (!started) return
        viewModelScope.launch {
            val result = storage.createProject(name)
            stateful.update {
                if (this is ProjectsState.Ready) {
                    when (result) {
                        is Result.Success -> ProjectsState.Ready(
                            projects = (projects + result.value).distinct().sortedWith(projectNameOrder),
                            creation = ProjectCreationState.Created,
                        )
                        is Result.Failure -> copy(creation = ProjectCreationState.Failed(result.error))
                    }
                } else {
                    this
                }
            }
        }
    }

    fun clearCreationResult() {
        stateful.update {
            if (this is ProjectsState.Ready && creation != ProjectCreationState.Creating) {
                copy(creation = ProjectCreationState.Idle)
            } else {
                this
            }
        }
    }
}

private fun ProjectCreationState.canCreate(): Boolean =
    this == ProjectCreationState.Idle || this is ProjectCreationState.Failed
