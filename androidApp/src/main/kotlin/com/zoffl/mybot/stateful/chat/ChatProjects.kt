package com.zoffl.mybot.stateful.chat
import com.zoffl.mybot.util.Result
import kotlinx.coroutines.flow.StateFlow
import com.zoffl.mybot.stateful.projects.ProjectSessionRegistryState

interface ChatProjects {
    val state: StateFlow<ProjectSessionRegistryState>
    suspend fun select(projectId: String?): Result<Unit, String>
    suspend fun clear(): Result<Unit, String>
}
