package com.zoffl.mybot.gateway.runtime

import com.zoffl.mybot.BuildConfig
import com.zoffl.mybot.gateway.chat.ChatImage
import com.zoffl.mybot.gateway.settings.ModelRef
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import kotlinx.serialization.Serializable

sealed interface DecodedWireEvent {
    data class Snapshot(val snapshot: SessionSnapshot, val error: String? = null) : DecodedWireEvent
    data class Response(val id: String, val command: String, val success: Boolean, val error: String? = null) : DecodedWireEvent
    data class Fatal(val error: String) : DecodedWireEvent
    data object Ignored : DecodedWireEvent
}

private const val ABSENT_HISTORY_CURSOR = "\u0000absent"

@Serializable
private data class WireModelRef(val provider: String, val modelId: String)

@Serializable
private data class WireCompletedAssistantMessage(val durableId: String, val messageId: String)

@Serializable
private data class WireSessionEvent(
    val id: String? = null,
    val type: String = "",
    val command: String = "",
    val success: Boolean? = null,
    val error: String? = null,
    val data: WireSessionData? = null,
    val reason: String? = null,
    val attempt: Int? = null,
    val maxAttempts: Int? = null,
    val delayMs: Long? = null,
    val pollAt: Long? = null,
    val toolName: String? = null,
)

@Serializable
private data class WireSessionData(
    val model: WireModelRef? = null,
    val messages: List<WireSessionMessage>? = null,
    val disposition: String? = null,
    val thinkingLevel: String? = null,
    val isStreaming: Boolean? = null,
    val isBusy: Boolean? = null,
    val activity: String? = null,
    val activityMessage: String? = null,
    val historyCursor: String? = ABSENT_HISTORY_CURSOR,
    val hasOlderMessages: Boolean? = null,
    val completedAssistantMessage: WireCompletedAssistantMessage? = null,
    val modelName: String? = null,
)

@Serializable
private data class WireSessionMessage(
    val role: String,
    val content: List<WireSessionContent>,
    val errorMessage: String? = null,
    val toolCallId: String? = null,
    val id: String? = null,
    val toolName: String? = null,
    val isError: Boolean = false,
)

@Serializable
private data class WireSessionContent(
    val type: String,
    val text: String? = null,
    val id: String? = null,
    val path: String? = null,
    val mimeType: String? = null,
    val name: String? = null,
    val arguments: String? = null,
)

@Serializable
data class WireSessionCommand(
    val id: String,
    val type: String,
    val message: String? = null,
    val before: String? = null,
    val images: List<WireSessionImage> = emptyList(),
)

@Serializable
data class WireSessionImage(val path: String, val mimeType: String)

@Serializable
private data class WireScreenshotMetrics(val width: Float? = null, val height: Float? = null)

@Serializable
private data class WireScreenshotEntry(val command: String? = null, val result: WireScreenshotMetrics? = null)

@Serializable
private data class WireScreenshotOutput(val results: List<WireScreenshotEntry> = emptyList())

@Serializable
private data class WireEmptyObject(val unused: Unit? = null)

@Serializable
private data class WirePhoneAction(
    val command: String? = null,
    val x: Double? = null,
    val y: Double? = null,
    val action: String? = null,
)

@Serializable
private data class WirePhoneToolArguments(
    val apps: WireEmptyObject? = null,
    val actions: List<WirePhoneAction?> = emptyList(),
    val screenshot: Boolean? = null,
)

@Serializable
private data class WireCommandToolArguments(
    val path: String? = null,
    val command: String? = null,
    val pattern: String? = null,
)

fun decodeSessionHostEvent(line: String): Result<DecodedWireEvent, String> {
    val event = captureResult({ it.message ?: "Could not read the session event." }) {
        val normalized = normalizeSessionSnapshotJson(line)
        appJson.decodeFromString<WireHostEventEnvelope<WireSessionEvent>>(normalized).event
    }.getOrElse { return Result.Failure(it) }
    return interpretSessionEvent(event)
}

fun decodeSessionWireEvent(source: String): Result<DecodedWireEvent, String> {
    val event = captureResult({ it.message ?: "Could not read the session event." }) {
        val normalized = normalizeSessionSnapshotJson(source)
        appJson.decodeFromString<WireSessionEvent>(normalized)
    }.getOrElse { return Result.Failure(it) }
    return interpretSessionEvent(event)
}

private fun interpretSessionEvent(event: WireSessionEvent): Result<DecodedWireEvent, String> = when (event.type) {
    "fatal" -> Result.Success(DecodedWireEvent.Fatal(event.error ?: "The agent session stopped."))
    "response" -> {
        val id = event.id?.takeIf { it.isNotBlank() } ?: return Result.Failure("${BuildConfig.APP_NAME} response is missing its request ID.")
        if (event.command.isBlank()) return Result.Failure("${BuildConfig.APP_NAME} response is missing its command.")
        val success = event.success ?: return Result.Failure("${BuildConfig.APP_NAME} response is missing its result.")
        Result.Success(DecodedWireEvent.Response(id, event.command, success, event.error))
    }
    "snapshot" -> decodeSnapshot(event)
    else -> Result.Success(DecodedWireEvent.Ignored)
}

private fun decodeSnapshot(event: WireSessionEvent): Result<DecodedWireEvent, String> {
    val state = event.data ?: return Result.Failure("${BuildConfig.APP_NAME} did not supply conversation state.")
    val messages = state.messages ?: return Result.Failure("${BuildConfig.APP_NAME} conversation state is missing messages.")
    if (state.historyCursor === ABSENT_HISTORY_CURSOR) return Result.Failure("${BuildConfig.APP_NAME} conversation state is missing historyCursor.")
    val hasOlderMessages = state.hasOlderMessages ?: return Result.Failure("${BuildConfig.APP_NAME} conversation state is missing hasOlderMessages.")
    val isStreaming = state.isStreaming ?: return Result.Failure("${BuildConfig.APP_NAME} conversation state is missing isStreaming.")
    val isBusy = state.isBusy ?: return Result.Failure("${BuildConfig.APP_NAME} conversation state is missing isBusy.")
    val thinkingLevel = state.thinkingLevel ?: return Result.Failure("${BuildConfig.APP_NAME} conversation state is missing thinkingLevel.")
    val activityName = state.activity ?: return Result.Failure("${BuildConfig.APP_NAME} conversation state is missing activity.")
    val activityMessage = state.activityMessage ?: return Result.Failure("${BuildConfig.APP_NAME} conversation state is missing activityMessage.")
    if (messages.any { m -> m.content.any { it.type == "toolCall" && it.id == null } }) {
        return Result.Failure("${BuildConfig.APP_NAME} supplied a tool call without an ID.")
    }
    val level = parseThinkingLevel(thinkingLevel) ?: return Result.Failure("${BuildConfig.APP_NAME} supplied an unsupported thinking level.")
    val activity = parseActivity(event, activityName).getOrElse { return Result.Failure(it) }
    val snapshot = SessionSnapshot(
        model = state.model?.let { ModelRef(it.provider, it.modelId) },
        modelName = state.modelName,
        messages = messages.mapNotNull(::toChatMessage),
        thinkingLevel = level,
        isStreaming = isStreaming,
        isBusy = isBusy,
        activity = activity,
        activityMessage = activityMessage,
        historyCursor = state.historyCursor,
        hasOlderMessages = hasOlderMessages,
        completedAssistantMessage = state.completedAssistantMessage?.let { CompletedAssistantMessage(it.durableId, it.messageId) },
    )
    return Result.Success(DecodedWireEvent.Snapshot(snapshot, event.error))
}

private fun parseActivity(event: WireSessionEvent, value: String): Result<PiActivity, String> = when (value) {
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
        val attempt = event.attempt ?: return Result.Failure("${BuildConfig.APP_NAME} retry state is incomplete.")
        val delayMs = event.delayMs ?: return Result.Failure("${BuildConfig.APP_NAME} retry state is incomplete.")
        if (attempt <= 0 || delayMs < 0 || event.maxAttempts != null && event.maxAttempts <= 0) {
            return Result.Failure("${BuildConfig.APP_NAME} supplied an unsupported retry state.")
        }
        val reason = event.reason?.let { parseCompactionReason(it) ?: return Result.Failure("${BuildConfig.APP_NAME} supplied an unsupported compaction reason.") }
        Result.Success(PiActivity.Retrying(attempt, event.maxAttempts, delayMs, reason))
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
                ChatContent.ToolCall(id, name, block.arguments.orEmpty(), parseToolCallDetails(name, block.arguments))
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

fun parseToolCallDetails(name: String, arguments: String?): ChatToolCallDetails? {
    if (arguments.isNullOrBlank()) return null
    if (name == "phone") {
        val parsed = captureResult("Invalid phone arguments.") {
            appJson.decodeFromString<WirePhoneToolArguments>(arguments)
        }.getOrElse { return null }
        if (parsed.apps != null) return ChatToolCallDetails.PhoneApps
        val actions = parsed.actions.filterNotNull().map(::parsePhoneToolAction)
        return ChatToolCallDetails.Phone(actions, parsed.screenshot != false)
    }
    val parsed = captureResult("Invalid tool arguments.") {
        appJson.decodeFromString<WireCommandToolArguments>(arguments)
    }.getOrElse { return null }
    val target = when (name) {
        "read", "write", "edit" -> parsed.path?.substringAfterLast('/')?.substringAfterLast('\\')
        "bash" -> parsed.command
        "find", "grep" -> parsed.pattern
        "ls" -> parsed.path
        else -> null
    }?.takeIf { it.isNotBlank() }
    return target?.let(ChatToolCallDetails::Command)
}

fun parseScreenshotSize(output: String?): ScreenshotSize? {
    if (output.isNullOrBlank()) return null
    val parsed = captureResult("Invalid tool details.") {
        appJson.decodeFromString<WireScreenshotOutput>(output)
    }.getOrElse { null } ?: return null
    val screenshot = parsed.results.lastOrNull { it.command == "screenshot" }?.result ?: return null
    val width = screenshot.width ?: return null
    val height = screenshot.height ?: return null
    return if (width > 0f && height > 0f) ScreenshotSize(width, height) else null
}

private fun parsePhoneToolAction(action: WirePhoneAction): PhoneToolAction = when (val command = action.command) {
    "tap" -> {
        val x = action.x
        val y = action.y
        PhoneToolAction.Tap(
            if (x != null && y != null && x.isFinite() && y.isFinite()) {
                PhoneTapLocation(x.toFloat(), y.toFloat(), formatPhoneCoord(x), formatPhoneCoord(y))
            } else null,
        )
    }
    "long-press" -> PhoneToolAction.LongPress
    "swipe" -> PhoneToolAction.Swipe
    "type" -> PhoneToolAction.Type
    "editor-action" -> PhoneToolAction.EditorAction
    "press" -> PhoneToolAction.Press(action.action.orEmpty())
    "intent" -> PhoneToolAction.OpenApp
    "wait" -> PhoneToolAction.Wait
    else -> PhoneToolAction.Other(command)
}

private fun formatPhoneCoord(value: Double): String =
    if (value % 1.0 == 0.0 && value in Long.MIN_VALUE.toDouble()..Long.MAX_VALUE.toDouble()) value.toLong().toString()
    else value.toString()

fun parseThinkingLevel(value: String?): ThinkingLevel? = ThinkingLevel.entries.firstOrNull { it.name.lowercase() == value }

private fun parseCompactionReason(value: String?): CompactionReason? = when (value) {
    "manual" -> CompactionReason.Manual
    "overflow" -> CompactionReason.Overflow
    "threshold" -> CompactionReason.Threshold
    else -> null
}

fun encodeSessionCommand(
    id: String,
    type: String,
    message: String? = null,
    before: String? = null,
    images: List<ChatImage> = emptyList(),
): HostCommand<WireSessionCommand> = HostCommand(
    WireSessionCommand.serializer(),
    WireSessionCommand(id, type, message, before, images.map { WireSessionImage(it.path, it.mimeType) }),
)

private class JsonFrame(val isObject: Boolean, var expectKey: Boolean = isObject, var activeKey: String? = null)

private fun normalizeSessionSnapshotJson(source: String): String {
    if (!source.contains("\"content\"") && !source.contains("\"arguments\"")) return source
    val out = StringBuilder(source.length + 64)
    val stack = ArrayDeque<JsonFrame>()
    var i = 0
    while (i < source.length) {
        val ch = source[i]
        when {
            ch.isWhitespace() -> {
                out.append(ch)
                i++
            }
            ch == '{' -> {
                val frame = stack.lastOrNull()
                if (frame != null && frame.isObject && !frame.expectKey && frame.activeKey == "arguments") {
                    val end = scanBalancedValue(source, i)
                    if (end > i) {
                        out.append(appJson.encodeToString(source.substring(i, end)))
                        i = end
                        frame.activeKey = null
                    } else {
                        out.append(ch)
                        i++
                    }
                } else {
                    stack.addLast(JsonFrame(isObject = true))
                    out.append(ch)
                    i++
                }
            }
            ch == '[' -> {
                stack.addLast(JsonFrame(isObject = false))
                out.append(ch)
                i++
            }
            ch == '}' || ch == ']' -> {
                if (stack.isNotEmpty()) stack.removeLast()
                out.append(ch)
                i++
            }
            ch == ':' -> {
                stack.lastOrNull()?.let { if (it.isObject) it.expectKey = false }
                out.append(ch)
                i++
            }
            ch == ',' -> {
                stack.lastOrNull()?.let {
                    if (it.isObject) {
                        it.expectKey = true
                        it.activeKey = null
                    }
                }
                out.append(ch)
                i++
            }
            ch == '"' -> {
                val end = scanStringEnd(source, i)
                if (end < 0) return source
                val token = source.substring(i, end)
                val frame = stack.lastOrNull()
                if (frame != null && frame.isObject && frame.expectKey) {
                    frame.activeKey = if (token == "\"content\"") "content" else if (token == "\"arguments\"") "arguments" else null
                    out.append(token)
                } else if (frame != null && frame.isObject && !frame.expectKey && frame.activeKey == "content") {
                    out.append("""[{"type":"text","text":""").append(token).append("}]")
                    frame.activeKey = null
                } else {
                    out.append(token)
                }
                i = end
            }
            else -> {
                out.append(ch)
                i++
            }
        }
    }
    return out.toString()
}

private fun scanStringEnd(source: String, start: Int): Int {
    var i = start + 1
    while (i < source.length) {
        val c = source[i]
        if (c == '\\') i += 2
        else if (c == '"') return i + 1
        else i++
    }
    return -1
}

private fun scanBalancedValue(source: String, start: Int): Int {
    var depth = 0
    var i = start
    while (i < source.length) {
        when (source[i]) {
            '"' -> {
                val end = scanStringEnd(source, i)
                if (end < 0) return -1
                i = end
            }
            '{', '[' -> {
                depth++
                i++
            }
            '}', ']' -> {
                depth--
                i++
                if (depth == 0) return i
            }
            else -> i++
        }
    }
    return -1
}
