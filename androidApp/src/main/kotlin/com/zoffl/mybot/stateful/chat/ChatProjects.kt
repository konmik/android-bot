package com.zoffl.mybot.stateful.chat
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.stateful.projects.ProjectSessionState
import kotlinx.coroutines.flow.StateFlow
import com.zoffl.mybot.stateful.projects.ProjectChatsState

interface ChatProjects {
    val state: StateFlow<ProjectChatsState>
    fun context(id: String): Result<ChatConversation, String>
    suspend fun select(projectId: String?): Result<Unit, String>
}

interface ChatConversation {
    val state: StateFlow<ProjectSessionState>
    suspend fun send(prompt: ChatPrompt): Boolean
    fun acceptsImages(): Boolean
    suspend fun loadOlder()
}
