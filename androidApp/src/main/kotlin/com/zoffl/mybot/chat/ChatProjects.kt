package com.zoffl.mybot.chat
import com.zoffl.mybot.result.Result
import kotlinx.coroutines.flow.StateFlow

interface ChatProjects {
    val state: StateFlow<ChatState>
    suspend fun select(projectId: String?): Result<Unit, String>
    suspend fun clear(): Result<Unit, String>
}
