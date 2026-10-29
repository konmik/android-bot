package com.zoffl.mybot.chat
import kotlinx.coroutines.flow.StateFlow

interface ChatProjects {
    val state: StateFlow<ChatState>
    suspend fun select(projectId: String?)
    suspend fun clear()
}
