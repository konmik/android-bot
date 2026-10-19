package com.zoffl.mybot.runtime

import com.zoffl.mybot.chat.ChatMessage
import com.zoffl.mybot.chat.ChatContent
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ChatRole
import com.zoffl.mybot.chat.ChatState
import org.json.JSONArray
import org.json.JSONObject

internal fun chatMessage(message: JSONObject): ChatMessage? {
    val role = when (message.optString("role")) {
        "user" -> ChatRole.User
        "assistant" -> ChatRole.Assistant
        "toolResult" -> ChatRole.Tool
        else -> return null
    }
    val content = message.opt("content")
    val blocks: List<ChatContent> = when (content) {
        is String -> listOf(ChatContent.Text(content))
        is JSONArray -> (0 until content.length()).mapNotNull { index ->
            val block = content.optJSONObject(index) ?: return@mapNotNull null
            when (block.optString("type")) {
                "text" -> ChatContent.Text(block.optString("text"))
                "toolCall" -> ChatContent.ToolCall(block.getString("id"))
                else -> null
            }
        }
        else -> emptyList()
    }
    val error = message.optString("errorMessage").takeIf { it.isNotBlank() }
    return ChatMessage(
        role,
        if (error == null) blocks else blocks + ChatContent.Text(error),
        message.optString("toolCallId").takeIf { it.isNotBlank() },
    )
}

internal fun ChatState.receive(event: JSONObject): ChatState {
    return when (event.optString("type")) {
        "response" -> when {
            !event.optBoolean("success") -> copy(
                phase = if (phase == ChatPhase.Starting) ChatPhase.Failed else ChatPhase.Ready,
                error = event.optString("error", "The assistant rejected the request."),
            )
            event.optString("command") == "get_messages" -> {
                val history = event.getJSONObject("data").getJSONArray("messages")
                copy(messages = (0 until history.length()).mapNotNull { chatMessage(history.getJSONObject(it)) })
            }
            event.optString("command") == "prompt" && event.optJSONObject("data")?.optString("disposition") == "handled" ->
                copy(phase = ChatPhase.Ready)
            else -> this
        }
        "message_start" -> {
            val message = chatMessage(event.getJSONObject("message")) ?: return this
            copy(messages = messages + message)
        }
        "message_update" -> {
            val update = event.optJSONObject("assistantMessageEvent") ?: return this
            val last = messages.lastOrNull() ?: return this
            if (last.role != ChatRole.Assistant) return this
            val content = last.content.toMutableList()
            when (update.optString("type")) {
                "toolcall_start" -> content.add(ChatContent.ToolCall(update.getString("id")))
                "text_delta" -> {
                    val text = content.lastOrNull() as? ChatContent.Text
                    if (text == null) content.add(ChatContent.Text(update.optString("delta")))
                    else content[content.lastIndex] = text.copy(text = text.text + update.optString("delta"))
                }
                else -> return this
            }
            copy(messages = messages.dropLast(1) + last.copy(content = content))
        }
        "message_end" -> {
            val message = chatMessage(event.getJSONObject("message")) ?: return this
            if (messages.lastOrNull()?.role != message.role) copy(messages = messages + message)
            else copy(messages = messages.dropLast(1) + message)
        }
        "agent_settled" -> copy(phase = ChatPhase.Ready)
        else -> this
    }
}

internal fun promptCommand(id: String, prompt: String): JSONObject = JSONObject()
    .put("id", id)
    .put("type", "prompt")
    .put("message", prompt)
