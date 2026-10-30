package com.zoffl.mybot.chat
import com.zoffl.mybot.result.Result
import kotlinx.coroutines.flow.StateFlow
import com.zoffl.mybot.projects.ProjectSessionsState

interface ChatProjects {
    val state: StateFlow<ProjectSessionsState>
    suspend fun select(projectId: String?): Result<Unit, String>
    suspend fun clear(): Result<Unit, String>
}
