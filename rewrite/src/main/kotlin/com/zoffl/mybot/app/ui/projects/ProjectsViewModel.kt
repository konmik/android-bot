package com.zoffl.mybot.app.ui.projects

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.app.gateway.ProjectStorage
import com.zoffl.mybot.app.util.Result
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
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
    private val mutableState = MutableStateFlow<ProjectsState>(ProjectsState.Loading)
    val state = mutableState.asStateFlow()

    init {
        viewModelScope.launch {
            val loaded = when (val projects = storage.listProjects()) {
                is Result.Success -> ProjectsState.Ready(projects.value.sortedWith(projectOrder))
                is Result.Failure -> {
                    Log.e("Projects", projects.error)
                    ProjectsState.Unavailable
                }
            }
            mutableState.update { loaded }
        }
    }

    fun createProject(name: String) {
        val previous = mutableState.getAndUpdate { current ->
            if (current is ProjectsState.Ready && current.creation.canCreate()) {
                current.copy(creation = ProjectCreation.Creating)
            } else {
                current
            }
        }
        if (previous !is ProjectsState.Ready || !previous.creation.canCreate()) return
        viewModelScope.launch {
            val created = when (val result = storage.createProject(name)) {
                is Result.Success -> ProjectsState.Ready(
                    projects = (previous.projects + result.value).distinct().sortedWith(projectOrder),
                    creation = ProjectCreation.Created,
                )
                is Result.Failure -> previous.copy(creation = ProjectCreation.Failed(result.error))
            }
            mutableState.update { created }
        }
    }

    fun clearCreationResult() {
        mutableState.update { current ->
            if (current is ProjectsState.Ready && current.creation != ProjectCreation.Creating) {
                current.copy(creation = ProjectCreation.Idle)
            } else {
                current
            }
        }
    }
}

private fun ProjectCreation.canCreate(): Boolean = this == ProjectCreation.Idle || this is ProjectCreation.Failed
