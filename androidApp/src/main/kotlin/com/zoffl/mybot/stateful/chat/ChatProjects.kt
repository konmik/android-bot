package com.zoffl.mybot.stateful.chat

import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.projects.ProjectSession
import com.zoffl.mybot.stateful.projects.ProjectSessionState
import kotlinx.coroutines.flow.StateFlow

class ChatConversation(
    private val projects: ProjectChats,
    private val id: String,
    private val session: ProjectSession,
) {
    val state: StateFlow<ProjectSessionState> get() = session.state
    fun acceptsImages() = true
    suspend fun send(prompt: ChatPrompt) = projects.send(id, prompt.text, prompt.images)
    suspend fun steer(prompt: ChatPrompt) = projects.steer(id, prompt.text, prompt.images)
    suspend fun control(action: ChatControl) = projects.control(id, action)
    suspend fun loadOlder() = projects.loadOlder(id)
}
