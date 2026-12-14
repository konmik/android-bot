package com.zoffl.mybot.gateway.runtime

import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.BuildConfig
import com.zoffl.mybot.gateway.chat.ChatImage
import com.zoffl.mybot.stateful.chat.ChatMessage
import com.zoffl.mybot.stateful.chat.ChatContent
import com.zoffl.mybot.stateful.chat.ChatRole
import com.zoffl.mybot.stateful.chat.ChatToolCallDetails
import com.zoffl.mybot.stateful.chat.CompactionReason
import com.zoffl.mybot.stateful.chat.PhoneTapLocation
import com.zoffl.mybot.stateful.chat.PhoneToolAction
import com.zoffl.mybot.stateful.chat.PiActivity
import com.zoffl.mybot.stateful.chat.ScreenshotSize
import com.zoffl.mybot.stateful.chat.ThinkingLevel
import com.zoffl.mybot.util.appJson
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.jsonObject

fun decodeSessionEvent(element: JsonObject): Result<SessionEvent, String> {
    val event = captureResult({ it.message ?: "Could not read the session event." }) { appJson.decodeFromJsonElement<SessionEvent>(element) }.getOrElse { return Result.Failure(it) }
    if (event.type == "response") {
        if (event.id.isNullOrBlank()) return Result.Failure("${BuildConfig.APP_NAME} response is missing its request ID.")
        if (event.command.isBlank()) return Result.Failure("${BuildConfig.APP_NAME} response is missing its command.")
        if ("success" !in element) return Result.Failure("${BuildConfig.APP_NAME} response is missing its result.")
    }
    if (event.isSnapshot) {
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
            "toolCall" -> {
                val name = block.name.orEmpty()
                ChatContent.ToolCall(
                    id = block.id!!,
                    name = name,
                    arguments = block.arguments?.toString().orEmpty(),
                    details = parseToolCallDetails(name, block.arguments),
                )
            }
            else -> null
        }
    }
    val error = message.errorMessage?.takeIf { it.isNotBlank() }
    val content = if (error == null) blocks else blocks + ChatContent.Text(error)
    val screenshotSize = if (role == ChatRole.Tool) {
        parseScreenshotSize(content.filterIsInstance<ChatContent.Text>().joinToString("\n") { it.text })
    } else null
    return ChatMessage(
        role = role,
        content = content,
        toolCallId = message.toolCallId?.takeIf { it.isNotBlank() },
        id = message.id,
        toolName = message.toolName,
        isError = message.isError,
        screenshotSize = screenshotSize,
    )
}

fun parseToolCallDetails(name: String, arguments: JsonObject?): ChatToolCallDetails? {
    if (arguments == null) return null
    if (name == "phone") {
        if ("apps" in arguments) return ChatToolCallDetails.PhoneApps
        val actions = (arguments["actions"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>().map(::parsePhoneToolAction)
        val includesScreenshot = (arguments["screenshot"] as? JsonPrimitive)?.booleanOrNull != false
        return ChatToolCallDetails.Phone(actions, includesScreenshot)
    }
    val target = when (name) {
        "read", "write", "edit" -> arguments.primitiveText("path")?.substringAfterLast('/')?.substringAfterLast('\\')
        "bash" -> arguments.primitiveText("command")
        "find", "grep" -> arguments.primitiveText("pattern")
        "ls" -> arguments.primitiveText("path")
        else -> null
    }?.takeIf { it.isNotBlank() }
    return target?.let(ChatToolCallDetails::Command)
}

fun parseScreenshotSize(output: String?): ScreenshotSize? {
    if (output.isNullOrBlank()) return null
    val parsed = captureResult("Invalid tool details.") { Json.parseToJsonElement(output) as? JsonObject }.getOrElse { null } ?: return null
    val screenshot = (parsed["results"] as? JsonArray)
        ?.filterIsInstance<JsonObject>()?.lastOrNull { it.primitiveText("command") == "screenshot" }
        ?.get("result") as? JsonObject ?: return null
    val width = (screenshot["width"] as? JsonPrimitive)?.floatOrNull ?: return null
    val height = (screenshot["height"] as? JsonPrimitive)?.floatOrNull ?: return null
    return if (width > 0f && height > 0f) ScreenshotSize(width, height) else null
}

private fun parsePhoneToolAction(action: JsonObject): PhoneToolAction = when (val command = action.primitiveText("command")) {
    "tap" -> {
        val xPrimitive = action["x"] as? JsonPrimitive
        val yPrimitive = action["y"] as? JsonPrimitive
        val x = xPrimitive?.floatOrNull
        val y = yPrimitive?.floatOrNull
        PhoneToolAction.Tap(if (x != null && y != null) PhoneTapLocation(x, y, xPrimitive.content, yPrimitive.content) else null)
    }
    "long-press" -> PhoneToolAction.LongPress
    "swipe" -> PhoneToolAction.Swipe
    "type" -> PhoneToolAction.Type
    "editor-action" -> PhoneToolAction.EditorAction
    "press" -> PhoneToolAction.Press(action.primitiveText("action").orEmpty())
    "intent" -> PhoneToolAction.OpenApp
    "wait" -> PhoneToolAction.Wait
    else -> PhoneToolAction.Other(command)
}

private fun JsonObject.primitiveText(key: String): String? = (get(key) as? JsonPrimitive)?.content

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
