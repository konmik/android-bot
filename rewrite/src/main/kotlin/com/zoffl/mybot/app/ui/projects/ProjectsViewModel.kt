package com.zoffl.mybot.app.ui.projects

import androidx.lifecycle.ViewModel
import com.zoffl.mybot.app.stateful.ProjectStore
import com.zoffl.mybot.app.stateful.ProjectsState
import com.zoffl.mybot.app.util.Result
import kotlinx.coroutines.flow.StateFlow

class ProjectsViewModel(private val projectStore: ProjectStore) : ViewModel() {
    val state: StateFlow<ProjectsState> = projectStore.state

    suspend fun createProject(name: String): Result<String, String> =
        projectStore.createProject(name)
}
