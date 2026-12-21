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

private fun commandTargetExtractors(): Map<String, (WireCommandToolArguments) -> String?> = mapOf(
    "read" to ::extractCommandFileName,
    "write" to ::extractCommandFileName,
    "edit" to ::extractCommandFileName,
    "bash" to { it.command },
    "find" to { it.pattern },
    "grep" to { it.pattern },
    "ls" to { it.path },
)

private val STATIC_PHONE_ACTIONS: Map<String, PhoneToolAction> = mapOf(
    "long-press" to PhoneToolAction.LongPress,
    "swipe" to PhoneToolAction.Swipe,
    "type" to PhoneToolAction.Type,
    "editor-action" to PhoneToolAction.EditorAction,
    "intent" to PhoneToolAction.OpenApp,
    "wait" to PhoneToolAction.Wait,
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

fun parseToolCallDetails(name: String, arguments: String?): ChatToolCallDetails? {
    if (arguments.isNullOrBlank()) return null
    if (name == "phone") return parsePhoneToolDetails(arguments)
    return parseCommandToolDetails(name, arguments)
}

private fun parsePhoneToolDetails(arguments: String): ChatToolCallDetails? {
    val parsed = captureResult("Invalid phone arguments.") {
        appJson.decodeFromString<WirePhoneToolArguments>(arguments)
    }
    if (parsed is Result.Failure) return null
    val args = (parsed as Result.Success).value
    if (args.apps != null) return ChatToolCallDetails.PhoneApps
    return ChatToolCallDetails.Phone(parsePhoneActions(args.actions), args.screenshot != false)
}

private fun parsePhoneActions(actions: List<WirePhoneAction?>): List<PhoneToolAction> {
    val parsed = mutableListOf<PhoneToolAction>()
    for (action in actions) {
        if (action != null) parsed.add(parsePhoneToolAction(action))
    }
    return parsed
}

private fun parseCommandToolDetails(name: String, arguments: String): ChatToolCallDetails? {
    val extractor = commandTargetExtractors()[name] ?: return null
    val parsed = captureResult("Invalid tool arguments.") {
        appJson.decodeFromString<WireCommandToolArguments>(arguments)
    }
    if (parsed is Result.Failure) return null
    val target = nonBlankOrNull(extractor((parsed as Result.Success).value)) ?: return null
    return ChatToolCallDetails.Command(target)
}

private fun extractCommandFileName(args: WireCommandToolArguments): String? =
    args.path?.substringAfterLast('/')?.substringAfterLast('\\')

fun parseScreenshotSize(output: String?): ScreenshotSize? {
    if (output.isNullOrBlank()) return null
    val parsed = captureResult("Invalid tool details.") {
        appJson.decodeFromString<WireScreenshotOutput>(output)
    }
    if (parsed is Result.Failure) return null
    val metrics = findLastScreenshotMetrics((parsed as Result.Success).value.results) ?: return null
    return buildScreenshotSize(metrics)
}

private fun findLastScreenshotMetrics(results: List<WireScreenshotEntry>): WireScreenshotMetrics? {
    for (index in results.lastIndex downTo 0) {
        val entry = results[index]
        if (entry.command == "screenshot") return entry.result
    }
    return null
}

private fun buildScreenshotSize(metrics: WireScreenshotMetrics): ScreenshotSize? {
    val width = metrics.width ?: return null
    val height = metrics.height ?: return null
    return if (isPositiveDimension(width, height)) ScreenshotSize(width, height) else null
}

private fun isPositiveDimension(width: Float, height: Float): Boolean = width > 0f && height > 0f

private fun parsePhoneToolAction(action: WirePhoneAction): PhoneToolAction {
    val command = action.command
    if (command == "tap") return PhoneToolAction.Tap(parseTapLocation(action.x, action.y))
    if (command == "press") return parsePressAction(action)
    return STATIC_PHONE_ACTIONS[command] ?: PhoneToolAction.Other(command)
}

private fun parsePressAction(action: WirePhoneAction): PhoneToolAction = PhoneToolAction.Press(action.action.orEmpty())

private fun parseTapLocation(x: Double?, y: Double?): PhoneTapLocation? {
    if (x == null || y == null) return null
    if (!areFiniteCoords(x, y)) return null
    return PhoneTapLocation(x.toFloat(), y.toFloat(), formatPhoneCoord(x), formatPhoneCoord(y))
}

private fun areFiniteCoords(x: Double, y: Double): Boolean = x.isFinite() && y.isFinite()

private fun nonBlankOrNull(value: String?): String? =
    if (value != null && value.isNotBlank()) value else null

private fun formatPhoneCoord(value: Double): String =
    if (value % 1.0 == 0.0 && value in Long.MIN_VALUE.toDouble()..Long.MAX_VALUE.toDouble()) value.toLong().toString()
    else value.toString()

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

private class JsonFrame(val isObject: Boolean, var expectKey: Boolean = isObject, var activeKey: String? = null)

private class JsonNormalizer(private val source: String) {
    private val out = StringBuilder(source.length + 64)
    private val stack = ArrayDeque<JsonFrame>()
    private var index = 0

    fun normalize(): String {
        while (index < source.length) {
            if (!step()) return source
        }
        return out.toString()
    }

    private fun step(): Boolean {
        val ch = source[index]
        if (ch == '"') return consumeString()
        if (ch == '{') {
            consumeOpenBrace()
            return true
        }
        consumeNonStringChar(ch)
        return true
    }

    private fun consumeNonStringChar(ch: Char) {
        if (ch == '[') stack.addLast(JsonFrame(isObject = false))
        else if (isCloseBracket(ch)) popFrame()
        else updateDelimiterState(ch)
        out.append(ch)
        index++
    }

    private fun popFrame() {
        if (stack.isNotEmpty()) stack.removeLast()
    }

    private fun updateDelimiterState(ch: Char) {
        if (ch == ':') markExpectValue()
        else if (ch == ',') markNextObjectEntry()
    }

    private fun markExpectValue() {
        val frame = stack.lastOrNull()
        if (frame != null && frame.isObject) frame.expectKey = false
    }

    private fun markNextObjectEntry() {
        val frame = stack.lastOrNull()
        if (frame != null && frame.isObject) {
            frame.expectKey = true
            frame.activeKey = null
        }
    }

    private fun consumeOpenBrace() {
        val frame = stack.lastOrNull()
        if (frame != null && isObjectValueFor(frame, "arguments")) {
            consumeArgumentsObject(frame)
            return
        }
        stack.addLast(JsonFrame(isObject = true))
        out.append('{')
        index++
    }

    private fun consumeArgumentsObject(frame: JsonFrame) {
        val end = scanBalancedValue(source, index)
        if (end > index) {
            out.append(appJson.encodeToString(source.substring(index, end)))
            index = end
            frame.activeKey = null
        } else {
            out.append('{')
            index++
        }
    }

    private fun consumeString(): Boolean {
        val end = scanStringEnd(source, index)
        if (end < 0) return false
        emitStringToken(source.substring(index, end))
        index = end
        return true
    }

    private fun emitStringToken(token: String) {
        val frame = stack.lastOrNull()
        if (frame != null && frame.isObject && frame.expectKey) {
            frame.activeKey = trackedKeyName(token)
            out.append(token)
            return
        }
        emitNonKeyStringToken(frame, token)
    }

    private fun emitNonKeyStringToken(frame: JsonFrame?, token: String) {
        if (frame != null && isObjectValueFor(frame, "content")) {
            out.append("""[{"type":"text","text":""").append(token).append("}]")
            frame.activeKey = null
        } else {
            out.append(token)
        }
    }

    private fun isObjectValueFor(frame: JsonFrame, key: String): Boolean {
        if (!frame.isObject || frame.expectKey) return false
        return frame.activeKey == key
    }

    private fun trackedKeyName(token: String): String? {
        if (token == "\"content\"") return "content"
        return if (token == "\"arguments\"") "arguments" else null
    }
}

private fun normalizeSessionSnapshotJson(source: String): String {
    if (!source.contains("\"content\"") && !source.contains("\"arguments\"")) return source
    return JsonNormalizer(source).normalize()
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
        val ch = source[i]
        if (ch == '"') {
            i = scanStringEnd(source, i)
            if (i < 0) return -1
        } else {
            depth += bracketDelta(ch)
            i++
            if (isBalancedEnd(ch, depth)) return i
        }
    }
    return -1
}

private fun isBalancedEnd(ch: Char, depth: Int): Boolean = depth == 0 && isCloseBracket(ch)

private fun bracketDelta(ch: Char): Int {
    if (isOpenBracket(ch)) return 1
    return if (isCloseBracket(ch)) -1 else 0
}

private fun isOpenBracket(ch: Char): Boolean = ch == '{' || ch == '['

private fun isCloseBracket(ch: Char): Boolean = ch == '}' || ch == ']'
