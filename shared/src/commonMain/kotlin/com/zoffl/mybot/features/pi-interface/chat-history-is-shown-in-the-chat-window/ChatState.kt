package com.zoffl.mybot.features.pi

enum class ChatPhase { Starting, Ready, Responding, Failed }

enum class ChatRole { User, Assistant, Tool }

data class ChatMessage(val role: ChatRole, val text: String)

data class ChatState(
    val phase: ChatPhase = ChatPhase.Starting,
    val messages: List<ChatMessage> = emptyList(),
    val error: String? = null,
)
