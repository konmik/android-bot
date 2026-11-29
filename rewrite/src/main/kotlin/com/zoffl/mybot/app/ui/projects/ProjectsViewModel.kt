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
    data class Ready(val projects: List<String>, val creation: ProjectCreation = ProjectCreation.Idle) : ProjectsState
    data object Unavailable : ProjectsState
}

sealed interface ProjectCreation {
    data object Idle : ProjectCreation
    data object Creating : ProjectCreation
    data object Created : ProjectCreation
    data class Failed(val error: String) : ProjectCreation
}

private val projectOrder = String.CASE_INSENSITIVE_ORDER.then(naturalOrder())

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
                is Result.Success -> ProjectsState.Ready(projects.value.sortedWith(projectOrder))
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
                copy(creation = ProjectCreation.Creating)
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
                            projects = (projects + result.value).distinct().sortedWith(projectOrder),
                            creation = ProjectCreation.Created,
                        )
                        is Result.Failure -> copy(creation = ProjectCreation.Failed(result.error))
                    }
                } else {
                    this
                }
            }
        }
    }

    fun clearCreationResult() {
        stateful.update {
            if (this is ProjectsState.Ready && creation != ProjectCreation.Creating) {
                copy(creation = ProjectCreation.Idle)
            } else {
                this
            }
        }
    }
}

private fun ProjectCreation.canCreate(): Boolean = this == ProjectCreation.Idle || this is ProjectCreation.Failed
