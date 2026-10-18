package com.zoffl.mybot.chat

enum class ChatPhase { Starting, Ready, Responding, Failed }

enum class ChatRole { User, Assistant, Tool }

data class ChatMessage(val role: ChatRole, val text: String)

data class ChatState(
    val phase: ChatPhase = ChatPhase.Starting,
    val messages: List<ChatMessage> = emptyList(),
    val error: String? = null,
)
