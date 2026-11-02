package com.zoffl.mybot.stateful.chat
import com.zoffl.mybot.result.Result
import kotlinx.coroutines.flow.StateFlow
import com.zoffl.mybot.stateful.projects.ProjectSessionsState

interface ChatProjects {
    val state: StateFlow<ProjectSessionsState>
    suspend fun select(projectId: String?): Result<Unit, String>
    suspend fun clear(): Result<Unit, String>
}
