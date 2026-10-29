package com.zoffl.mybot.runtime

import com.zoffl.mybot.BuildConfig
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
        require(!event.id.isNullOrBlank()) { "${BuildConfig.APP_NAME} response is missing its request ID." }
        require(event.command.isNotBlank()) { "${BuildConfig.APP_NAME} response is missing its command." }
        require("success" in (element as JsonObject)) { "${BuildConfig.APP_NAME} response is missing its result." }
    }
    if (event.hasNativeState) {
        val data = (element as JsonObject)["data"] as? JsonObject
            ?: error("${BuildConfig.APP_NAME} did not supply conversation state.")
        for (field in listOf("messages", "historyCursor", "hasOlderMessages", "isStreaming", "isBusy", "thinkingLevel", "activity", "activityMessage")) {
            require(field in data && (field == "historyCursor" || data[field] != JsonNull)) {
                "${BuildConfig.APP_NAME} conversation state is missing $field."
            }
        }
        val state = requireNotNull(event.data)
        thinkingLevel(state.thinkingLevel)
        require(state.activity in setOf("idle", "working", "compacting", "retrying")) {
            "${BuildConfig.APP_NAME} supplied an unsupported conversation activity."
        }
        if (state.activity == "compacting") compactionReason(event.reason)
    }
    if (event.hasNativeState && event.data?.activity == "retrying") {
        require("attempt" in (element as JsonObject) && "delayMs" in element) { "${BuildConfig.APP_NAME} retry state is incomplete." }
        require(event.attempt > 0 && event.delayMs >= 0 && (event.maxAttempts == null || event.maxAttempts > 0)) {
            "${BuildConfig.APP_NAME} supplied an unsupported retry state."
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
            messages = data.messages.mapNotNull(::chatMessage),
            historyCursor = data.historyCursor,
            hasOlderMessages = data.hasOlderMessages,
            error = event.error,
        ).receiveNativeStatus(event)
    }
    "response" -> when {
        event.command == "load_history" && !event.success -> copy(
            loadingHistory = false,
            historyError = event.error ?: "Could not load older messages.",
        )
        event.command == "load_history" -> {
            val data = checkNotNull(event.data)
            receiveNativeStatus(event).copy(
                messages = data.messages.mapNotNull(::chatMessage),
                historyCursor = data.historyCursor,
                hasOlderMessages = data.hasOlderMessages,
                loadingHistory = false,
                historyError = null,
            )
        }
        !event.success -> copy(
            phase = if (phase == ChatPhase.Starting) ChatPhase.Failed else phase,
            error = event.error ?: "${BuildConfig.APP_NAME} rejected the request.",
        )
        event.command == "get_state" -> receiveNativeStatus(event)
        event.command == "get_messages" -> {
            val data = checkNotNull(event.data)
            receiveNativeStatus(event).copy(
                messages = data.messages.mapNotNull(::chatMessage),
                historyCursor = data.historyCursor,
                hasOlderMessages = data.hasOlderMessages,
            )
        }
        else -> this
    }
    else -> this
}

private fun ChatState.receiveNativeStatus(event: SessionEvent): ChatState {
    val data = checkNotNull(event.data)
    return copy(
        model = data.model,
        phase = if (data.isStreaming || data.isBusy) ChatPhase.Responding else ChatPhase.Ready,
        agentBusy = data.isBusy,
        thinkingLevel = thinkingLevel(data.thinkingLevel),
        activity = when (data.activity) {
            "compacting" -> PiActivity.Compacting(compactionReason(event.reason))
            "retrying" -> PiActivity.Retrying(event.attempt, event.maxAttempts, event.delayMs)
            "idle" -> PiActivity.Idle
            "working" -> PiActivity.Working
            else -> error("${BuildConfig.APP_NAME} supplied an unsupported conversation activity.")
        },
        activityMessage = requireNotNull(data.activityMessage),
    )
}

private fun thinkingLevel(value: String?): ThinkingLevel =
    requireNotNull(ThinkingLevel.entries.firstOrNull { it.name.lowercase() == value }) {
        "${BuildConfig.APP_NAME} supplied an unsupported thinking level."
    }

private fun compactionReason(value: String?): CompactionReason = when (value) {
    "manual" -> CompactionReason.Manual
    "overflow" -> CompactionReason.Overflow
    "threshold" -> CompactionReason.Threshold
    else -> error("${BuildConfig.APP_NAME} supplied an unsupported compaction reason.")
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
)

@Serializable
internal data class SessionImage(val path: String, val mimeType: String)

internal fun promptCommand(id: String, prompt: String, images: List<ChatImage> = emptyList()) =
    SessionCommand(id, "prompt", prompt, images = images.map { SessionImage(it.path, it.mimeType) })
