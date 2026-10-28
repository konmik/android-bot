package com.zoffl.mybot.chat

interface ChatProjects {
    val state: kotlinx.coroutines.flow.StateFlow<ChatState>
    suspend fun select(projectId: String?)
    suspend fun clear()
}
