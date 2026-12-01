package com.zoffl.mybot.app.stateful

import com.zoffl.mybot.app.gateway.ProjectStorage
import com.zoffl.mybot.app.util.AppDispatchers
import com.zoffl.mybot.app.util.Result
import com.zoffl.mybot.app.util.Stateful
import com.zoffl.mybot.app.util.stateful
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch

sealed interface ProjectsState {
    data object Loading : ProjectsState
    data class Ready(val projects: List<String>) : ProjectsState
    data object Unavailable : ProjectsState
}

private val projectNameOrder = String.CASE_INSENSITIVE_ORDER.then(naturalOrder())

class ProjectStore(
    private val storage: ProjectStorage,
    dispatchers: AppDispatchers,
) {
    private val scope = CoroutineScope(dispatchers.io)
    private val stateful: Stateful<ProjectsState> = stateful(
        scope = scope,
        initial = ProjectsState.Loading,
        reduce = { this },
        combined = emptyFlow<Unit>(),
    )
    val state: StateFlow<ProjectsState> = stateful.state

    init {
        scope.launch { collectProjects() }
    }

    suspend fun createProject(name: String): Result<String, String> =
        storage.createProject(name)

    private suspend fun collectProjects() {
        while (true) {
            val snapshot = storage.receiveProjects()
            stateful.update { toProjectsState(snapshot) }
            if (snapshot is Result.Failure) return
        }
    }
}

private fun toProjectsState(snapshot: Result<List<String>, String>): ProjectsState = when (snapshot) {
    is Result.Success -> ProjectsState.Ready(snapshot.value.sortedWith(projectNameOrder))
    is Result.Failure -> ProjectsState.Unavailable
}
