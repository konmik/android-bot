package com.zoffl.mybot.gateway.runtime

import com.zoffl.mybot.BuildConfig
import com.zoffl.mybot.gateway.chat.ChatImage
import com.zoffl.mybot.gateway.settings.ModelRef
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonTransformingSerializer
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.jsonObject

sealed interface DecodedWireEvent {
    data class Snapshot(val snapshot: SessionSnapshot, val error: String? = null) : DecodedWireEvent
    data class Response(val id: String, val command: String, val success: Boolean, val error: String? = null) : DecodedWireEvent
    data class Fatal(val error: String) : DecodedWireEvent
    data object Ignored : DecodedWireEvent
}

@Serializable
private data class WireModelRef(val provider: String, val modelId: String)

@Serializable
private data class WireCompletedAssistantMessage(val durableId: String, val messageId: String)

@Serializable
private data class WireSessionEvent(
    val id: String? = null, val type: String = "", val command: String = "", val success: Boolean = false,
    val error: String? = null, val data: WireSessionData? = null, val reason: String? = null,
    val attempt: Int = 0, val maxAttempts: Int? = null, val delayMs: Long = 0, val pollAt: Long? = null, val toolName: String? = null,
)

@Serializable
private data class WireSessionData(
    val model: WireModelRef? = null, val messages: List<WireSessionMessage> = emptyList(), val disposition: String? = null,
    val thinkingLevel: String? = null, val isStreaming: Boolean = false, val isBusy: Boolean = false,
    val activity: String? = null, val activityMessage: String? = null, val historyCursor: String? = null,
    val hasOlderMessages: Boolean = false, val completedAssistantMessage: WireCompletedAssistantMessage? = null, val modelName: String? = null,
)

@Serializable
private data class WireSessionMessage(
    val role: String, @Serializable(with = WireContentSerializer::class) val content: List<WireSessionContent>,
    val errorMessage: String? = null, val toolCallId: String? = null, val id: String? = null, val toolName: String? = null, val isError: Boolean = false,
)

@Serializable
private data class WireSessionContent(
    val type: String, val text: String? = null, val id: String? = null, val path: String? = null,
    val mimeType: String? = null, val name: String? = null, val arguments: JsonObject? = null,
)

@Serializable
private data class WireSessionCommand(
    val id: String, val type: String, val message: String? = null, val before: String? = null, val images: List<WireSessionImage> = emptyList(),
)

@Serializable
private data class WireSessionImage(val path: String, val mimeType: String)

private object WireContentSerializer : JsonTransformingSerializer<List<WireSessionContent>>(ListSerializer(WireSessionContent.serializer())) {
    override fun transformDeserialize(element: JsonElement): JsonElement = when (element) {
        is JsonPrimitive -> {
            if (!element.isString) throw SerializationException("${BuildConfig.APP_NAME} supplied unsupported message content.")
            JsonArray(listOf(Json.encodeToJsonElement(WireSessionContent.serializer(), WireSessionContent("text", element.content))))
        }
        is JsonArray -> {
            if (element.any { it !is JsonObject }) throw SerializationException("${BuildConfig.APP_NAME} supplied unsupported message content.")
            element
        }
        else -> throw SerializationException("${BuildConfig.APP_NAME} supplied unsupported message content.")
    }
}

fun decodeSessionWireEvent(element: JsonObject): Result<DecodedWireEvent, String> {
    val event = captureResult({ it.message ?: "Could not read the session event." }) {
        appJson.decodeFromJsonElement<WireSessionEvent>(element)
    }.getOrElse { return Result.Failure(it) }
    return when (event.type) {
        "fatal" -> Result.Success(DecodedWireEvent.Fatal(event.error ?: "The agent session stopped."))
        "response" -> {
            val id = event.id?.takeIf { it.isNotBlank() } ?: return Result.Failure("${BuildConfig.APP_NAME} response is missing its request ID.")
            if (event.command.isBlank()) return Result.Failure("${BuildConfig.APP_NAME} response is missing its command.")
            if ("success" !in element) return Result.Failure("${BuildConfig.APP_NAME} response is missing its result.")
            Result.Success(DecodedWireEvent.Response(id, event.command, event.success, event.error))
        }
        "snapshot" -> decodeSnapshot(element, event)
        else -> Result.Success(DecodedWireEvent.Ignored)
    }
}

private fun decodeSnapshot(element: JsonObject, event: WireSessionEvent): Result<DecodedWireEvent, String> {
    val state = event.data ?: return Result.Failure("${BuildConfig.APP_NAME} did not supply conversation state.")
    val data = element["data"] as? JsonObject ?: return Result.Failure("${BuildConfig.APP_NAME} did not supply conversation state.")
    for (field in listOf("messages", "historyCursor", "hasOlderMessages", "isStreaming", "isBusy", "thinkingLevel", "activity", "activityMessage")) {
        if (field !in data || field != "historyCursor" && data[field] == JsonNull) {
            return Result.Failure("${BuildConfig.APP_NAME} conversation state is missing $field.")
        }
    }
    if (state.messages.any { m -> m.content.any { it.type == "toolCall" && it.id == null } }) {
        return Result.Failure("${BuildConfig.APP_NAME} supplied a tool call without an ID.")
    }
    val level = parseThinkingLevel(state.thinkingLevel) ?: return Result.Failure("${BuildConfig.APP_NAME} supplied an unsupported thinking level.")
    val activity = parseActivity(element, event, state.activity).getOrElse { return Result.Failure(it) }
    val activityMessage = state.activityMessage ?: return Result.Failure("${BuildConfig.APP_NAME} conversation state is missing activityMessage.")
    val snapshot = SessionSnapshot(
        model = state.model?.let { ModelRef(it.provider, it.modelId) },
        modelName = state.modelName,
        messages = state.messages.mapNotNull(::toChatMessage),
        thinkingLevel = level,
        isStreaming = state.isStreaming,
        isBusy = state.isBusy,
        activity = activity,
        activityMessage = activityMessage,
        historyCursor = state.historyCursor,
        hasOlderMessages = state.hasOlderMessages,
        completedAssistantMessage = state.completedAssistantMessage?.let { CompletedAssistantMessage(it.durableId, it.messageId) },
    )
    return Result.Success(DecodedWireEvent.Snapshot(snapshot, event.error))
}

private fun parseActivity(element: JsonObject, event: WireSessionEvent, value: String?): Result<PiActivity, String> = when (value) {
    "idle" -> Result.Success(PiActivity.Idle)
    "working" -> Result.Success(PiActivity.Working)
    "waiting" -> {
        val pollAt = event.pollAt?.takeIf { it >= 0 } ?: return Result.Failure("${BuildConfig.APP_NAME} supplied an incomplete deferred response state.")
        Result.Success(PiActivity.Waiting(pollAt))
    }
    "running_tool" -> {
        val name = event.toolName?.takeIf { it.isNotBlank() } ?: return Result.Failure("${BuildConfig.APP_NAME} supplied an incomplete running tool state.")
        Result.Success(PiActivity.RunningTool(name))
    }
    "compacting" -> {
        val reason = parseCompactionReason(event.reason) ?: return Result.Failure("${BuildConfig.APP_NAME} supplied an unsupported compaction reason.")
        Result.Success(PiActivity.Compacting(reason))
    }
    "retrying" -> {
        if ("attempt" !in element || "delayMs" !in element) return Result.Failure("${BuildConfig.APP_NAME} retry state is incomplete.")
        if (event.attempt <= 0 || event.delayMs < 0 || event.maxAttempts != null && event.maxAttempts <= 0) {
            return Result.Failure("${BuildConfig.APP_NAME} supplied an unsupported retry state.")
        }
        val reason = event.reason?.let { parseCompactionReason(it) ?: return Result.Failure("${BuildConfig.APP_NAME} supplied an unsupported compaction reason.") }
        Result.Success(PiActivity.Retrying(event.attempt, event.maxAttempts, event.delayMs, reason))
    }
    else -> Result.Failure("${BuildConfig.APP_NAME} supplied an unsupported conversation activity.")
}

private fun toChatMessage(message: WireSessionMessage): ChatMessage? {
    val role = when (message.role) {
        "user" -> ChatRole.User
        "assistant" -> ChatRole.Assistant
        "toolResult" -> ChatRole.Tool
        else -> return null
    }
    val blocks = message.content.mapNotNull { block ->
        when (block.type) {
            "text" -> ChatContent.Text(block.text.orEmpty())
            "image" -> block.path?.let { p -> block.mimeType?.let { ChatContent.Image(ChatImage(p, it)) } }
            "toolCall" -> block.id?.let { id ->
                val name = block.name.orEmpty()
                ChatContent.ToolCall(id, name, block.arguments?.toString().orEmpty(), parseToolCallDetails(name, block.arguments))
            }
            else -> null
        }
    }
    val error = message.errorMessage?.takeIf { it.isNotBlank() }
    val content = if (error == null) blocks else blocks + ChatContent.Text(error)
    val screenshotSize = if (role == ChatRole.Tool) {
        parseScreenshotSize(content.filterIsInstance<ChatContent.Text>().joinToString("\n") { it.text })
    } else null
    return ChatMessage(role, content, message.toolCallId?.takeIf { it.isNotBlank() }, message.id, message.toolName, message.isError, screenshotSize)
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
    val screenshot = (parsed["results"] as? JsonArray)?.filterIsInstance<JsonObject>()
        ?.lastOrNull { it.primitiveText("command") == "screenshot" }?.get("result") as? JsonObject ?: return null
    val width = (screenshot["width"] as? JsonPrimitive)?.floatOrNull ?: return null
    val height = (screenshot["height"] as? JsonPrimitive)?.floatOrNull ?: return null
    return if (width > 0f && height > 0f) ScreenshotSize(width, height) else null
}

private fun parsePhoneToolAction(action: JsonObject): PhoneToolAction = when (val command = action.primitiveText("command")) {
    "tap" -> {
        val xp = action["x"] as? JsonPrimitive
        val yp = action["y"] as? JsonPrimitive
        val x = xp?.floatOrNull
        val y = yp?.floatOrNull
        PhoneToolAction.Tap(if (x != null && y != null) PhoneTapLocation(x, y, xp.content, yp.content) else null)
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

fun parseThinkingLevel(value: String?): ThinkingLevel? = ThinkingLevel.entries.firstOrNull { it.name.lowercase() == value }

private fun parseCompactionReason(value: String?): CompactionReason? = when (value) {
    "manual" -> CompactionReason.Manual
    "overflow" -> CompactionReason.Overflow
    "threshold" -> CompactionReason.Threshold
    else -> null
}

fun encodeSessionCommand(id: String, type: String, message: String? = null, before: String? = null, images: List<ChatImage> = emptyList()): JsonObject =
    appJson.encodeToJsonElement(WireSessionCommand.serializer(), WireSessionCommand(id, type, message, before, images.map { WireSessionImage(it.path, it.mimeType) })) as JsonObject
