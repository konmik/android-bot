package com.zoffl.mybot.runtime

import com.zoffl.mybot.chat.ChatImage
import com.zoffl.mybot.chat.ChatMessage
import com.zoffl.mybot.chat.ChatContent
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ChatRole
import com.zoffl.mybot.chat.ChatState
import com.zoffl.mybot.chat.CompactionReason
import com.zoffl.mybot.chat.PiActivity
import com.zoffl.mybot.chat.ThinkingLevel
import com.zoffl.mybot.serialization.appJson
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement

internal fun decodeSessionEvent(line: String): SessionEvent {
    val element = appJson.parseToJsonElement(line)
    val event = appJson.decodeFromJsonElement<SessionEvent>(element)
    if (event.type == "response") {
        require(!event.id.isNullOrBlank()) { "Pi response is missing its request ID." }
        require(event.command.isNotBlank()) { "Pi response is missing its command." }
        require("success" in (element as JsonObject)) { "Pi response is missing its result." }
    }
    if (event.type == "snapshot" || event.type == "response" && event.success &&
        event.command in setOf("get_state", "get_messages", "load_history")) {
        val data = (element as JsonObject)["data"] as? JsonObject
            ?: error("Pi did not supply conversation state.")
        for (field in listOf("messages", "historyCursor", "hasOlderMessages", "isStreaming", "isBusy", "thinkingLevel", "activity")) {
            require(field in data && (field == "historyCursor" || data[field] != JsonNull)) {
                "Pi conversation state is missing $field."
            }
        }
        val state = requireNotNull(event.data)
        thinkingLevel(state.thinkingLevel)
        require(state.activity in setOf("idle", "working", "compacting", "retrying")) {
            "Pi supplied an unsupported conversation activity."
        }
        if (event.type == "snapshot" && state.activity == "compacting") compactionReason(event.reason)
    }
    if (event.type in setOf("auto_retry_start", "summarization_retry_scheduled") ||
        event.type == "snapshot" && event.data?.activity == "retrying") {
        require("attempt" in (element as JsonObject) && "delayMs" in element) { "Pi retry state is incomplete." }
        require(event.attempt > 0 && event.delayMs >= 0 && (event.maxAttempts == null || event.maxAttempts > 0)) {
            "Pi supplied an unsupported retry state."
        }
    }
    return event
}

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
            "image" -> block.path?.let { path -> block.mimeType?.let { ChatContent.Image(ChatImage(path, it)) } }
            "toolCall" -> ChatContent.ToolCall(checkNotNull(block.id), block.name.orEmpty(), block.arguments?.toString().orEmpty())
            else -> null
        }
    }
    val error = message.errorMessage?.takeIf { it.isNotBlank() }
    return ChatMessage(role, if (error == null) blocks else blocks + ChatContent.Text(error),
        message.toolCallId?.takeIf { it.isNotBlank() }, message.id, message.toolName, message.isError)
}

internal fun ChatState.receive(event: SessionEvent): ChatState = when (event.type) {
    "snapshot" -> {
        val data = checkNotNull(event.data)
        copy(
            model = data.model,
            messages = data.messages.mapNotNull(::chatMessage),
            historyCursor = data.historyCursor,
            hasOlderMessages = data.hasOlderMessages,
            phase = if (data.isStreaming || data.isBusy) ChatPhase.Responding else ChatPhase.Ready,
            agentBusy = data.isBusy,
            error = event.error,
            thinkingLevel = thinkingLevel(data.thinkingLevel),
            activity = when (data.activity) {
                "compacting" -> PiActivity.Compacting(compactionReason(event.reason))
                "retrying" -> PiActivity.Retrying(event.attempt, event.maxAttempts, event.delayMs)
                "idle", "working" -> if (data.isStreaming || data.isBusy) PiActivity.Working else PiActivity.Idle
                else -> error("Pi supplied an unsupported conversation activity.")
            },
        )
    }
    "response" -> when {
        event.command == "load_history" && !event.success -> copy(
            loadingHistory = false,
            historyError = event.error ?: "Could not load older messages.",
        )
        event.command == "load_history" -> {
            val data = checkNotNull(event.data)
            copy(
                messages = data.messages.mapNotNull(::chatMessage),
                historyCursor = data.historyCursor,
                hasOlderMessages = data.hasOlderMessages,
                loadingHistory = false,
                historyError = null,
            )
        }
        !event.success -> copy(
            phase = if (phase == ChatPhase.Starting) ChatPhase.Failed else ChatPhase.Ready,
            error = event.error ?: "The assistant rejected the request.",
            activity = PiActivity.Idle,
        )
        event.command == "get_state" -> copy(thinkingLevel = thinkingLevel(event.data?.thinkingLevel), agentBusy = event.data?.isBusy == true)
        event.command == "get_messages" -> {
            val data = checkNotNull(event.data)
            copy(
                messages = data.messages.mapNotNull(::chatMessage),
                historyCursor = data.historyCursor,
                hasOlderMessages = data.hasOlderMessages,
                agentBusy = data.isBusy,
            )
        }
        event.command == "prompt" && event.data?.disposition == "handled" -> copy(phase = ChatPhase.Ready, activity = PiActivity.Idle)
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
        val updatedMessage = event.message?.let(::chatMessage)
        if (updatedMessage != null && last?.role == ChatRole.Assistant) {
            copy(messages = messages.dropLast(1) + updatedMessage)
        } else if (update == null || last?.role != ChatRole.Assistant) this else {
            val content = last.content.toMutableList()
            when (update.type) {
                "toolcall_start" -> content.add(ChatContent.ToolCall(checkNotNull(update.id), update.toolName.orEmpty(),
                    update.arguments?.toString().orEmpty()))
                "toolcall_delta", "toolcall_end" -> {
                    val index = if (update.id == null && content.getOrNull(update.contentIndex ?: -1) is ChatContent.ToolCall) {
                        requireNotNull(update.contentIndex)
                    } else content.indexOfLast { it is ChatContent.ToolCall && (update.id == null || it.id == update.id) }
                    val call = content.getOrNull(index) as? ChatContent.ToolCall
                    if (call != null) {
                        val complete = update.toolCall
                        content[index] = call.copy(
                            name = complete?.name ?: update.name ?: update.toolName ?: call.name,
                            arguments = complete?.arguments?.toString() ?: update.arguments?.toString()
                                ?: (call.arguments + update.delta.orEmpty()),
                        )
                    }
                }
                "text_delta" -> {
                    val text = content.lastOrNull() as? ChatContent.Text
                    if (text == null) content.add(ChatContent.Text(update.delta.orEmpty()))
                    else content[content.lastIndex] = text.copy(text = text.text + update.delta.orEmpty())
                }
            }
            copy(messages = messages.dropLast(1) + last.copy(content = content))
        }
    }
    "turn_start" -> copy(activity = PiActivity.Working)
    "agent_end" -> if (activity == PiActivity.Working) copy(activity = PiActivity.Idle) else this
    "compaction_start" -> copy(activity = PiActivity.Compacting(compactionReason(event.reason)))
    "compaction_end" -> if (activity is PiActivity.Compacting) copy(activity = PiActivity.Idle) else this
    "auto_retry_start", "summarization_retry_scheduled" -> copy(activity = PiActivity.Retrying(event.attempt, event.maxAttempts, event.delayMs))
    "auto_retry_end", "summarization_retry_finished" -> if (activity is PiActivity.Retrying) copy(activity = PiActivity.Idle) else this
    "summarization_retry_attempt_start" -> copy(activity = when (event.source) {
        "branchSummary" -> PiActivity.BranchSummary
        "compaction" -> PiActivity.Compacting(compactionReason(event.reason))
        else -> error("Pi supplied an unsupported summarization source.")
    })
    "thinking_level_changed" -> copy(thinkingLevel = thinkingLevel(event.level))
    "agent_settled" -> copy(phase = ChatPhase.Ready, activity = PiActivity.Idle)
    else -> this
}

private fun thinkingLevel(value: String?): ThinkingLevel =
    requireNotNull(ThinkingLevel.entries.firstOrNull { it.name.lowercase() == value }) {
        "Pi supplied an unsupported thinking level."
    }

private fun compactionReason(value: String?): CompactionReason = when (value) {
    "manual" -> CompactionReason.Manual
    "overflow" -> CompactionReason.Overflow
    "threshold" -> CompactionReason.Threshold
    else -> error("Pi supplied an unsupported compaction reason.")
}

@Serializable
internal data class SessionCommand(
    val id: String,
    val type: String,
    val message: String? = null,
    val before: String? = null,
    val images: List<SessionImage> = emptyList(),
    val model: com.zoffl.mybot.settings.ModelRef? = null,
    val persist: Boolean = false,
    val conditional: Boolean = false,
    val expectedModel: com.zoffl.mybot.settings.ModelRef? = null,
)

@Serializable
internal data class SessionImage(val path: String, val mimeType: String)

internal fun promptCommand(id: String, prompt: String, images: List<ChatImage> = emptyList()) =
    SessionCommand(id, "prompt", prompt, images = images.map { SessionImage(it.path, it.mimeType) })
