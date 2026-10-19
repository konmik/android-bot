package com.zoffl.mybot.runtime

import com.zoffl.mybot.chat.ChatMessage
import com.zoffl.mybot.chat.ChatContent
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ChatRole
import com.zoffl.mybot.chat.ChatState
import kotlinx.serialization.Serializable

internal fun chatMessage(message: SessionMessage): ChatMessage? {
    val role = when (message.role) {
        "user" -> ChatRole.User
        "assistant" -> ChatRole.Assistant
        "toolResult" -> ChatRole.Tool
        else -> return null
    }
    val blocks = message.content.mapNotNull { block ->
        when (block.type) {
            "text" -> ChatContent.Text(block.text.orEmpty())
            "toolCall" -> ChatContent.ToolCall(checkNotNull(block.id))
            else -> null
        }
    }
    val error = message.errorMessage?.takeIf { it.isNotBlank() }
    return ChatMessage(role, if (error == null) blocks else blocks + ChatContent.Text(error),
        message.toolCallId?.takeIf { it.isNotBlank() })
}

internal fun ChatState.receive(event: SessionEvent): ChatState = when (event.type) {
    "response" -> when {
        !event.success -> copy(
            phase = if (phase == ChatPhase.Starting) ChatPhase.Failed else ChatPhase.Ready,
            error = event.error ?: "The assistant rejected the request.",
        )
        event.command == "get_messages" -> copy(messages = checkNotNull(event.data).messages.mapNotNull(::chatMessage))
        event.command == "prompt" && event.data?.disposition == "handled" -> copy(phase = ChatPhase.Ready)
        else -> this
    }
    "message_start", "message_end" -> {
        val message = chatMessage(checkNotNull(event.message))
        when {
            message == null -> this
            event.type == "message_end" && messages.lastOrNull()?.role == message.role ->
                copy(messages = messages.dropLast(1) + message)
            else -> copy(messages = messages + message)
        }
    }
    "message_update" -> {
        val update = event.assistantMessageEvent
        val last = messages.lastOrNull()
        if (update == null || last?.role != ChatRole.Assistant) this else {
            val content = last.content.toMutableList()
            when (update.type) {
                "toolcall_start" -> content.add(ChatContent.ToolCall(checkNotNull(update.id)))
                "text_delta" -> {
                    val text = content.lastOrNull() as? ChatContent.Text
                    if (text == null) content.add(ChatContent.Text(update.delta.orEmpty()))
                    else content[content.lastIndex] = text.copy(text = text.text + update.delta.orEmpty())
                }
            }
            copy(messages = messages.dropLast(1) + last.copy(content = content))
        }
    }
    "agent_settled" -> copy(phase = ChatPhase.Ready)
    else -> this
}

@Serializable
internal data class SessionCommand(val id: String, val type: String, val message: String? = null)

internal fun promptCommand(id: String, prompt: String) = SessionCommand(id, "prompt", prompt)
