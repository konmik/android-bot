package com.zoffl.android.bot.gateway.runtime

import com.zoffl.android.bot.BuildConfig
import com.zoffl.android.bot.gateway.chat.ChatImage
import com.zoffl.android.bot.gateway.settings.ModelRef
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.appJson
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.getOrElse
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

private data class ValidatedSnapshotCore(
    val messages: List<WireSessionMessage>,
    val hasOlderMessages: Boolean,
    val isStreaming: Boolean,
    val isBusy: Boolean,
)

private data class ValidatedSnapshotStatus(
    val thinkingLevel: ThinkingLevel,
    val activity: PiActivity,
    val activityMessage: String,
)

private fun sessionEventHandlers(): Map<String, (WireSessionEvent) -> Result<DecodedWireEvent, String>> = mapOf(
    "fatal" to ::decodeFatalEvent,
    "response" to ::decodeResponseEvent,
    "snapshot" to ::decodeSnapshot,
)

private fun activityParsers(): Map<String, (WireSessionEvent) -> Result<PiActivity, String>> = mapOf(
    "idle" to { Result.Success(PiActivity.Idle) },
    "working" to { Result.Success(PiActivity.Working) },
    "waiting" to ::parseWaitingActivity,
    "running_tool" to ::parseRunningToolActivity,
    "compacting" to ::parseCompactingActivity,
    "retrying" to ::parseRetryingActivity,
)

private val CHAT_ROLES: Map<String, ChatRole> = mapOf(
    "user" to ChatRole.User,
    "assistant" to ChatRole.Assistant,
    "toolResult" to ChatRole.Tool,
)

private fun contentBlockParsers(): Map<String, (WireSessionContent) -> ChatContent?> = mapOf(
    "text" to ::parseTextBlock,
    "image" to ::parseImageBlock,
    "toolCall" to ::parseToolCallBlock,
)

private fun interpretSessionEvent(event: WireSessionEvent): Result<DecodedWireEvent, String> =
    sessionEventHandlers()[event.type]?.invoke(event) ?: Result.Success(DecodedWireEvent.Ignored)

private fun decodeFatalEvent(event: WireSessionEvent): Result<DecodedWireEvent, String> =
    Result.Success(DecodedWireEvent.Fatal(event.error ?: "The agent session stopped."))

private fun decodeResponseEvent(event: WireSessionEvent): Result<DecodedWireEvent, String> {
    val id = nonBlankOrNull(event.id) ?: return Result.Failure("${BuildConfig.APP_NAME} response is missing its request ID.")
    if (event.command.isBlank()) return Result.Failure("${BuildConfig.APP_NAME} response is missing its command.")
    val success = event.success ?: return Result.Failure("${BuildConfig.APP_NAME} response is missing its result.")
    return Result.Success(DecodedWireEvent.Response(id, event.command, success, event.error))
}

private fun decodeSnapshot(event: WireSessionEvent): Result<DecodedWireEvent, String> {
    val state = event.data ?: return Result.Failure("${BuildConfig.APP_NAME} did not supply conversation state.")
    val core = extractSnapshotCore(state)
    if (core is Result.Failure) return core
    val status = extractSnapshotStatus(event, state)
    if (status is Result.Failure) return status
    return Result.Success(buildDecodedSnapshot(event, state, (core as Result.Success).value, (status as Result.Success).value))
}

private fun missingSnapshotField(field: String): Result.Failure<String> =
    Result.Failure("${BuildConfig.APP_NAME} conversation state is missing $field.")

private fun extractSnapshotCore(state: WireSessionData): Result<ValidatedSnapshotCore, String> {
    val messages = state.messages ?: return missingSnapshotField("messages")
    if (state.historyCursor === ABSENT_HISTORY_CURSOR) return missingSnapshotField("historyCursor")
    val hasOlderMessages = state.hasOlderMessages ?: return missingSnapshotField("hasOlderMessages")
    return extractSnapshotFlags(state, messages, hasOlderMessages)
}

private fun extractSnapshotFlags(
    state: WireSessionData,
    messages: List<WireSessionMessage>,
    hasOlderMessages: Boolean,
): Result<ValidatedSnapshotCore, String> {
    val isStreaming = state.isStreaming ?: return missingSnapshotField("isStreaming")
    val isBusy = state.isBusy ?: return missingSnapshotField("isBusy")
    if (hasToolCallWithoutId(messages)) return Result.Failure("${BuildConfig.APP_NAME} supplied a tool call without an ID.")
    return Result.Success(ValidatedSnapshotCore(messages, hasOlderMessages, isStreaming, isBusy))
}

private fun hasToolCallWithoutId(messages: List<WireSessionMessage>): Boolean {
    for (message in messages) {
        if (messageHasToolCallWithoutId(message)) return true
    }
    return false
}

private fun messageHasToolCallWithoutId(message: WireSessionMessage): Boolean {
    for (item in message.content) {
        if (item.type == "toolCall" && item.id == null) return true
    }
    return false
}

private fun extractSnapshotStatus(event: WireSessionEvent, state: WireSessionData): Result<ValidatedSnapshotStatus, String> {
    val thinkingName = state.thinkingLevel ?: return missingSnapshotField("thinkingLevel")
    val activityName = state.activity ?: return missingSnapshotField("activity")
    val activityMessage = state.activityMessage ?: return missingSnapshotField("activityMessage")
    return resolveSnapshotStatus(event, thinkingName, activityName, activityMessage)
}

private fun resolveSnapshotStatus(
    event: WireSessionEvent,
    thinkingName: String,
    activityName: String,
    activityMessage: String,
): Result<ValidatedSnapshotStatus, String> {
    val level = parseThinkingLevel(thinkingName)
        ?: return Result.Failure("${BuildConfig.APP_NAME} supplied an unsupported thinking level.")
    val activity = parseActivity(event, activityName)
    if (activity is Result.Failure) return activity
    return Result.Success(ValidatedSnapshotStatus(level, (activity as Result.Success).value, activityMessage))
}

private fun buildDecodedSnapshot(
    event: WireSessionEvent,
    state: WireSessionData,
    core: ValidatedSnapshotCore,
    status: ValidatedSnapshotStatus,
): DecodedWireEvent.Snapshot {
    val snapshot = SessionSnapshot(
        model = state.model?.let { ModelRef(it.provider, it.modelId) },
        modelName = state.modelName,
        messages = core.messages.mapNotNull(::toChatMessage),
        thinkingLevel = status.thinkingLevel,
        isStreaming = core.isStreaming,
        isBusy = core.isBusy,
        activity = status.activity,
        activityMessage = status.activityMessage,
        historyCursor = state.historyCursor,
        hasOlderMessages = core.hasOlderMessages,
        completedAssistantMessage = state.completedAssistantMessage?.let { CompletedAssistantMessage(it.durableId, it.messageId) },
    )
    return DecodedWireEvent.Snapshot(snapshot, event.error)
}

private fun parseActivity(event: WireSessionEvent, value: String): Result<PiActivity, String> =
    activityParsers()[value]?.invoke(event)
        ?: Result.Failure("${BuildConfig.APP_NAME} supplied an unsupported conversation activity.")

private fun parseWaitingActivity(event: WireSessionEvent): Result<PiActivity, String> {
    val pollAt = event.pollAt
    if (pollAt == null || pollAt < 0) {
        return Result.Failure("${BuildConfig.APP_NAME} supplied an incomplete deferred response state.")
    }
    return Result.Success(PiActivity.Waiting(pollAt))
}

private fun parseRunningToolActivity(event: WireSessionEvent): Result<PiActivity, String> {
    val name = nonBlankOrNull(event.toolName)
        ?: return Result.Failure("${BuildConfig.APP_NAME} supplied an incomplete running tool state.")
    return Result.Success(PiActivity.RunningTool(name))
}

private fun parseCompactingActivity(event: WireSessionEvent): Result<PiActivity, String> {
    val reason = parseCompactionReason(event.reason)
        ?: return Result.Failure("${BuildConfig.APP_NAME} supplied an unsupported compaction reason.")
    return Result.Success(PiActivity.Compacting(reason))
}

private fun parseRetryingActivity(event: WireSessionEvent): Result<PiActivity, String> {
    val attempt = event.attempt ?: return Result.Failure("${BuildConfig.APP_NAME} retry state is incomplete.")
    val delayMs = event.delayMs ?: return Result.Failure("${BuildConfig.APP_NAME} retry state is incomplete.")
    if (!isValidRetryTiming(attempt, delayMs, event.maxAttempts)) {
        return Result.Failure("${BuildConfig.APP_NAME} supplied an unsupported retry state.")
    }
    return buildRetryingActivity(attempt, event.maxAttempts, delayMs, event.reason)
}

private fun isValidRetryTiming(attempt: Int, delayMs: Long, maxAttempts: Int?): Boolean =
    attempt > 0 && delayMs >= 0 && isValidMaxAttempts(maxAttempts)

private fun isValidMaxAttempts(maxAttempts: Int?): Boolean = maxAttempts == null || maxAttempts > 0

private fun buildRetryingActivity(
    attempt: Int,
    maxAttempts: Int?,
    delayMs: Long,
    rawReason: String?,
): Result<PiActivity, String> {
    if (rawReason == null) return Result.Success(PiActivity.Retrying(attempt, maxAttempts, delayMs, null))
    val reason = parseCompactionReason(rawReason)
        ?: return Result.Failure("${BuildConfig.APP_NAME} supplied an unsupported compaction reason.")
    return Result.Success(PiActivity.Retrying(attempt, maxAttempts, delayMs, reason))
}

private fun toChatMessage(message: WireSessionMessage): ChatMessage? {
    val role = CHAT_ROLES[message.role] ?: return null
    val content = buildMessageContent(message)
    val screenshotSize = screenshotSizeForMessage(role, content)
    return ChatMessage(role, content, nonBlankOrNull(message.toolCallId), message.id, message.toolName, message.isError, screenshotSize)
}

private fun buildMessageContent(message: WireSessionMessage): List<ChatContent> {
    val blocks = message.content.mapNotNull(::toChatContent)
    val error = nonBlankOrNull(message.errorMessage)
    return if (error == null) blocks else blocks + ChatContent.Text(error)
}

private fun toChatContent(block: WireSessionContent): ChatContent? = contentBlockParsers()[block.type]?.invoke(block)

private fun parseTextBlock(block: WireSessionContent): ChatContent = ChatContent.Text(block.text.orEmpty())

private fun parseImageBlock(block: WireSessionContent): ChatContent? {
    val path = block.path ?: return null
    val mimeType = block.mimeType ?: return null
    return ChatContent.Image(ChatImage(path, mimeType))
}

private fun parseToolCallBlock(block: WireSessionContent): ChatContent? {
    val id = block.id ?: return null
    val name = block.name.orEmpty()
    return ChatContent.ToolCall(id, name, block.arguments.orEmpty(), parseToolCallDetails(name, block.arguments))
}

private fun screenshotSizeForMessage(role: ChatRole, content: List<ChatContent>): ScreenshotSize? {
    if (role != ChatRole.Tool) return null
    return parseScreenshotSize(joinTextBlocks(content))
}

private fun joinTextBlocks(content: List<ChatContent>): String {
    val parts = mutableListOf<String>()
    for (block in content) {
        if (block is ChatContent.Text) parts.add(block.text)
    }
    return parts.joinToString("\n")
}

private fun nonBlankOrNull(value: String?): String? =
    if (value != null && value.isNotBlank()) value else null

fun parseThinkingLevel(value: String?): ThinkingLevel? = ThinkingLevel.entries.firstOrNull { it.name.lowercase() == value }

private val COMPACTION_REASONS: Map<String, CompactionReason> = mapOf(
    "manual" to CompactionReason.Manual,
    "overflow" to CompactionReason.Overflow,
    "threshold" to CompactionReason.Threshold,
)

private fun parseCompactionReason(value: String?): CompactionReason? = COMPACTION_REASONS[value]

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
