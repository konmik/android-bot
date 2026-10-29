package com.zoffl.mybot.runtime

import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.captureResult
import com.zoffl.mybot.result.getOrElse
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
import com.zoffl.mybot.settings.ModelRef

fun decodeSessionEvent(line: String): Result<SessionEvent, String> {
    val element = captureResult({ it.message ?: "Could not read the session event." }) { appJson.parseToJsonElement(line) }.getOrElse { return Result.Failure(it) }
    val event = captureResult({ it.message ?: "Could not read the session event." }) { appJson.decodeFromJsonElement<SessionEvent>(element) }.getOrElse { return Result.Failure(it) }
    if (event.type == "response") {
        if (event.id.isNullOrBlank()) return Result.Failure("${BuildConfig.APP_NAME} response is missing its request ID.")
        if (event.command.isBlank()) return Result.Failure("${BuildConfig.APP_NAME} response is missing its command.")
        if (element !is JsonObject || "success" !in element) return Result.Failure("${BuildConfig.APP_NAME} response is missing its result.")
    }
    if (event.hasNativeState) {
        val data = (element as? JsonObject)?.get("data") as? JsonObject ?: return Result.Failure("${BuildConfig.APP_NAME} did not supply conversation state.")
        for (field in listOf("messages", "historyCursor", "hasOlderMessages", "isStreaming", "isBusy", "thinkingLevel", "activity", "activityMessage")) {
            if (field !in data || field != "historyCursor" && data[field] == JsonNull) return Result.Failure("${BuildConfig.APP_NAME} conversation state is missing $field.")
        }
        val state = event.data ?: return Result.Failure("${BuildConfig.APP_NAME} did not supply conversation state.")
        if (state.messages.any { message -> message.content.any { it.type == "toolCall" && it.id == null } }) return Result.Failure("${BuildConfig.APP_NAME} supplied a tool call without an ID.")
        if (thinkingLevel(state.thinkingLevel) == null) return Result.Failure("${BuildConfig.APP_NAME} supplied an unsupported thinking level.")
        if (NativeActivity.entries.none { it.name.lowercase() == state.activity }) return Result.Failure("${BuildConfig.APP_NAME} supplied an unsupported conversation activity.")
        if (state.activity == "compacting" && compactionReason(event.reason) == null) return Result.Failure("${BuildConfig.APP_NAME} supplied an unsupported compaction reason.")
        if (state.activity == "retrying") {
            if ("attempt" !in element || "delayMs" !in element) return Result.Failure("${BuildConfig.APP_NAME} retry state is incomplete.")
            if (event.attempt <= 0 || event.delayMs < 0 || event.maxAttempts != null && event.maxAttempts <= 0) return Result.Failure("${BuildConfig.APP_NAME} supplied an unsupported retry state.")
        }
    }
    return Result.Success(event)
}

fun chatMessage(message: SessionMessage): ChatMessage? {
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
            "toolCall" -> ChatContent.ToolCall(block.id!!, block.name.orEmpty(), block.arguments?.toString().orEmpty())
            else -> null
        }
    }
    val error = message.errorMessage?.takeIf { it.isNotBlank() }
    return ChatMessage(role, if (error == null) blocks else blocks + ChatContent.Text(error),
        message.toolCallId?.takeIf { it.isNotBlank() }, message.id, message.toolName, message.isError)
}

fun ChatState.receive(event: SessionEvent): ChatState = when (event.type) {
    "snapshot" -> {
        val data = event.data!!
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
            val data = event.data!!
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
            val data = event.data!!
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
    val data = event.data!!
    return copy(
        model = data.model,
        phase = if (data.isStreaming || data.isBusy) ChatPhase.Responding else ChatPhase.Ready,
        agentBusy = data.isBusy,
        thinkingLevel = thinkingLevel(data.thinkingLevel)!!,
        activity = when (NativeActivity.entries.firstOrNull { it.name.lowercase() == data.activity }!!) {
            NativeActivity.Compacting -> PiActivity.Compacting(compactionReason(event.reason)!!)
            NativeActivity.Retrying -> PiActivity.Retrying(event.attempt, event.maxAttempts, event.delayMs)
            NativeActivity.Idle -> PiActivity.Idle
            NativeActivity.Working -> PiActivity.Working
        },
        activityMessage = data.activityMessage!!,
    )
}

private enum class NativeActivity { Idle, Working, Compacting, Retrying }

private fun thinkingLevel(value: String?): ThinkingLevel? = ThinkingLevel.entries.firstOrNull { it.name.lowercase() == value }

private fun compactionReason(value: String?): CompactionReason? = when (value) {
    "manual" -> CompactionReason.Manual
    "overflow" -> CompactionReason.Overflow
    "threshold" -> CompactionReason.Threshold
    else -> null
}

@Serializable
data class SessionCommand(
    val id: String,
    val type: String,
    val message: String? = null,
    val before: String? = null,
    val images: List<SessionImage> = emptyList(),
    val model: ModelRef? = null,
    val persist: Boolean = false,
)

@Serializable
data class SessionImage(val path: String, val mimeType: String)

fun promptCommand(id: String, prompt: String, images: List<ChatImage> = emptyList()) =
    SessionCommand(id, "prompt", prompt, images = images.map { SessionImage(it.path, it.mimeType) })
