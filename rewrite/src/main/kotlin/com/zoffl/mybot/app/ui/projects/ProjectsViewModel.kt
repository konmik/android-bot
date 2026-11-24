package com.zoffl.mybot.app.ui.projects

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.app.gateway.ProjectStorage
import com.zoffl.mybot.app.util.Result
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

sealed interface ProjectsState {
    data object Loading : ProjectsState
    data class Ready(val projects: List<String>) : ProjectsState
    data object Unavailable : ProjectsState
}

class ProjectsViewModel(storage: ProjectStorage) : ViewModel() {
    private val mutableState = MutableStateFlow<ProjectsState>(ProjectsState.Loading)
    val state = mutableState.asStateFlow()

    init {
        viewModelScope.launch {
            val loaded = when (val projects = storage.listProjects()) {
                is Result.Success -> ProjectsState.Ready(projects.value)
                is Result.Failure -> {
                    Log.e("Projects", projects.error)
                    ProjectsState.Unavailable
                }
            }
            mutableState.update { loaded }
        }
    }
}
