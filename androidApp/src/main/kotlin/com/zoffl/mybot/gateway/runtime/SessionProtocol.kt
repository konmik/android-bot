package com.zoffl.mybot.gateway.runtime

import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.BuildConfig
import com.zoffl.mybot.stateful.chat.ChatImage
import com.zoffl.mybot.stateful.chat.ChatMessage
import com.zoffl.mybot.stateful.chat.ChatContent
import com.zoffl.mybot.stateful.chat.ChatRole
import com.zoffl.mybot.stateful.chat.CompactionReason
import com.zoffl.mybot.stateful.chat.PiActivity
import com.zoffl.mybot.stateful.chat.ThinkingLevel
import com.zoffl.mybot.util.appJson
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject

fun decodeSessionEvent(line: String): Result<SessionEvent, String> {
    val element = captureResult({ it.message ?: "Could not read the session event." }) { appJson.parseToJsonElement(line).jsonObject }.getOrElse { return Result.Failure(it) }
    return decodeSessionEvent(element)
}

fun decodeSessionEvent(element: JsonObject): Result<SessionEvent, String> {
    val event = captureResult({ it.message ?: "Could not read the session event." }) { appJson.decodeFromJsonElement<SessionEvent>(element) }.getOrElse { return Result.Failure(it) }
    if (event.type == "response") {
        if (event.id.isNullOrBlank()) return Result.Failure("${BuildConfig.APP_NAME} response is missing its request ID.")
        if (event.command.isBlank()) return Result.Failure("${BuildConfig.APP_NAME} response is missing its command.")
        if ("success" !in element) return Result.Failure("${BuildConfig.APP_NAME} response is missing its result.")
    }
    if (event.hasNativeState) {
        val state = event.data ?: return Result.Failure("${BuildConfig.APP_NAME} did not supply conversation state.")
        val data = element.getValue("data").jsonObject
        for (field in listOf("messages", "historyCursor", "hasOlderMessages", "isStreaming", "isBusy", "thinkingLevel", "activity", "activityMessage")) {
            if (field !in data || field != "historyCursor" && data[field] == JsonNull) return Result.Failure("${BuildConfig.APP_NAME} conversation state is missing $field.")
        }
        if (state.messages.any { message -> message.content.any { it.type == "toolCall" && it.id == null } }) return Result.Failure("${BuildConfig.APP_NAME} supplied a tool call without an ID.")
        if (thinkingLevel(state.thinkingLevel) == null) return Result.Failure("${BuildConfig.APP_NAME} supplied an unsupported thinking level.")
        if (NativeActivity.entries.none { it.value == state.activity }) return Result.Failure("${BuildConfig.APP_NAME} supplied an unsupported conversation activity.")
        if (state.activity == "compacting" && compactionReason(event.reason) == null) return Result.Failure("${BuildConfig.APP_NAME} supplied an unsupported compaction reason.")
        if (state.activity == "waiting" && (event.pollAt == null || event.pollAt < 0)) return Result.Failure("${BuildConfig.APP_NAME} supplied an incomplete deferred response state.")
        if (state.activity == "running_tool" && event.toolName.isNullOrBlank()) return Result.Failure("${BuildConfig.APP_NAME} supplied an incomplete running tool state.")
        if (state.activity == "retrying") {
            if ("attempt" !in element || "delayMs" !in element) return Result.Failure("${BuildConfig.APP_NAME} retry state is incomplete.")
            if (event.attempt <= 0 || event.delayMs < 0 || event.maxAttempts != null && event.maxAttempts <= 0) return Result.Failure("${BuildConfig.APP_NAME} supplied an unsupported retry state.")
            if (event.reason != null && compactionReason(event.reason) == null) return Result.Failure("${BuildConfig.APP_NAME} supplied an unsupported compaction reason.")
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

fun SessionEvent.nativeActivity(): PiActivity = when (NativeActivity.entries.firstOrNull { it.value == data!!.activity }!!) {
    NativeActivity.Compacting -> PiActivity.Compacting(compactionReason(reason)!!)
    NativeActivity.Retrying -> PiActivity.Retrying(attempt, maxAttempts, delayMs, compactionReason(reason))
    NativeActivity.Waiting -> PiActivity.Waiting(pollAt!!)
    NativeActivity.RunningTool -> PiActivity.RunningTool(toolName!!)
    NativeActivity.Idle -> PiActivity.Idle
    NativeActivity.Working -> PiActivity.Working
}

private enum class NativeActivity(val value: String) {
    Idle("idle"), Working("working"), Waiting("waiting"), RunningTool("running_tool"), Compacting("compacting"), Retrying("retrying")
}

fun thinkingLevel(value: String?): ThinkingLevel? = ThinkingLevel.entries.firstOrNull { it.name.lowercase() == value }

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
)

@Serializable
data class SessionImage(val path: String, val mimeType: String)

fun promptCommand(id: String, prompt: String, images: List<ChatImage> = emptyList()) =
    SessionCommand(id, "prompt", prompt, images = images.map { SessionImage(it.path, it.mimeType) })

fun steerCommand(id: String, prompt: String, images: List<ChatImage> = emptyList()) =
    SessionCommand(id, "steer", prompt, images = images.map { SessionImage(it.path, it.mimeType) })
