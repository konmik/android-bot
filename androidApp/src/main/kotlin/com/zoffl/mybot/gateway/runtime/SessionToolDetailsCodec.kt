package com.zoffl.mybot.gateway.runtime

import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.util.captureResult
import kotlinx.serialization.Serializable

@Serializable
private data class WireScreenshotMetrics(val width: Float? = null, val height: Float? = null)

@Serializable
private data class WireScreenshotEntry(val command: String? = null, val result: WireScreenshotMetrics? = null)

@Serializable
private data class WireControlResult(
    val width: Float? = null,
    val height: Float? = null,
    val results: List<WireScreenshotEntry> = emptyList(),
)

@Serializable
private data class WireControlOutput(val ok: Boolean? = null, val result: WireControlResult? = null)

@Serializable
private data class WireControlAction(
    val command: String? = null,
    val x: Double? = null,
    val y: Double? = null,
    val action: String? = null,
)

@Serializable
private data class WireCommandToolArguments(
    val path: String? = null,
    val command: String? = null,
    val pattern: String? = null,
)

private val STATIC_CONTROL_ACTIONS: Map<String, PhoneToolAction> = mapOf(
    "long-press" to PhoneToolAction.LongPress,
    "swipe" to PhoneToolAction.Swipe,
    "type" to PhoneToolAction.Type,
    "editor-action" to PhoneToolAction.EditorAction,
    "intent" to PhoneToolAction.OpenApp,
    "wait" to PhoneToolAction.Wait,
)

private val SHELL_TOKEN_REGEX = Regex("""'([^']*)'|"((?:\\.|[^"\\])*)"|((?:\\.|[^\s'"\\])+)""")
private val UNESCAPED_DOUBLE_QUOTE = Regex("""\\(["\\$`])""")
private val UNESCAPED_BARE = Regex("""\\(.)""")

fun parseToolCallDetails(name: String, arguments: String?): ChatToolCallDetails? {
    if (arguments.isNullOrBlank()) return null
    val parsed = captureResult("Invalid tool arguments.") {
        appJson.decodeFromString<WireCommandToolArguments>(arguments)
    }
    if (parsed is Result.Failure) return null
    val target = extractCommandTarget(name, (parsed as Result.Success).value)?.takeIf(String::isNotBlank) ?: return null
    return if (name == "bash") parseControlCommand(target) ?: ChatToolCallDetails.Command(target)
    else ChatToolCallDetails.Command(target)
}

private fun extractCommandTarget(name: String, args: WireCommandToolArguments): String? = when (name) {
    "read", "write", "edit" -> args.path?.substringAfterLast('/')?.substringAfterLast('\\')
    "bash" -> args.command
    "find", "grep" -> args.pattern
    "ls" -> args.path
    else -> null
}

private fun parseControlCommand(command: String): ChatToolCallDetails? {
    val tokens = splitShellTokens(command) ?: return null
    val scriptIndex = if (tokens.firstOrNull()?.let { it == "node" || it.endsWith("/node") } == true) 1 else 0
    val script = tokens.getOrNull(scriptIndex) ?: return null
    if (script != "control.mjs" && !script.endsWith("/control.mjs")) return null
    val subcommand = tokens.getOrNull(scriptIndex + 1) ?: return null
    return parseControlSubcommand(subcommand, tokens.subList(scriptIndex + 2, tokens.size))
}

private fun parseControlSubcommand(subcommand: String, rest: List<String>): ChatToolCallDetails? = when (subcommand) {
    "apps" -> ChatToolCallDetails.PhoneApps
    "screenshot" -> ChatToolCallDetails.Phone(emptyList(), includesScreenshot = true)
    "tap" -> ChatToolCallDetails.Phone(
        listOf(PhoneToolAction.Tap(parseTapLocation(rest.getOrNull(0)?.toDoubleOrNull(), rest.getOrNull(1)?.toDoubleOrNull()))),
        includesScreenshot = false,
    )
    "press" -> ChatToolCallDetails.Phone(
        listOf(PhoneToolAction.Press(rest.firstOrNull { !it.startsWith("-") }.orEmpty())),
        includesScreenshot = false,
    )
    "batch" -> parseBatchSubcommand(rest)
    else -> STATIC_CONTROL_ACTIONS[subcommand]?.let { ChatToolCallDetails.Phone(listOf(it), includesScreenshot = false) }
}

private fun parseBatchSubcommand(rest: List<String>): ChatToolCallDetails? {
    val payload = findBatchPayload(rest) ?: return null
    val parsed = captureResult("Invalid batch arguments.") {
        appJson.decodeFromString<List<WireControlAction?>>(payload)
    }
    if (parsed is Result.Failure) return null
    val actions = (parsed as Result.Success).value.filterNotNull().map(::parseControlAction)
    return ChatToolCallDetails.Phone(actions, includesScreenshot = "--no-screenshot" !in rest)
}

private fun findBatchPayload(rest: List<String>): String? {
    var index = 0
    while (index < rest.size) {
        val token = rest[index]
        if (token == "--timeout-ms") index += 2
        else if (token.startsWith("--")) index += 1
        else return token
    }
    return null
}

fun parseScreenshotSize(output: String?): ScreenshotSize? {
    if (output.isNullOrBlank()) return null
    val trimmed = output.trim()
    val decoded = decodeControlOutput(trimmed) ?: decodeLastLine(trimmed) ?: return null
    val result = decoded.result ?: return null
    val metrics = result.results.lastOrNull { it.command == "screenshot" }?.result
        ?: WireScreenshotMetrics(result.width, result.height)
    val width = metrics.width ?: return null
    val height = metrics.height ?: return null
    return if (width > 0f && height > 0f) ScreenshotSize(width, height) else null
}

private fun decodeControlOutput(text: String): WireControlOutput? =
    (captureResult("Invalid tool details.") { appJson.decodeFromString<WireControlOutput>(text) } as? Result.Success)?.value

private fun decodeLastLine(trimmed: String): WireControlOutput? {
    val newline = trimmed.lastIndexOf('\n')
    return if (newline < 0) null else decodeControlOutput(trimmed.substring(newline + 1).trim())
}

private fun parseControlAction(action: WireControlAction): PhoneToolAction = when (action.command) {
    "tap" -> PhoneToolAction.Tap(parseTapLocation(action.x, action.y))
    "press" -> PhoneToolAction.Press(action.action.orEmpty())
    else -> STATIC_CONTROL_ACTIONS[action.command] ?: PhoneToolAction.Other(action.command)
}

private fun parseTapLocation(x: Double?, y: Double?): PhoneTapLocation? {
    if (x == null || y == null || !x.isFinite() || !y.isFinite()) return null
    return PhoneTapLocation(x.toFloat(), y.toFloat(), formatCoordinate(x), formatCoordinate(y))
}

private fun formatCoordinate(value: Double): String =
    if (value % 1.0 == 0.0 && value in Long.MIN_VALUE.toDouble()..Long.MAX_VALUE.toDouble()) value.toLong().toString()
    else value.toString()

private fun splitShellTokens(input: String): List<String>? {
    val tokens = mutableListOf<String>()
    val current = StringBuilder()
    var hasToken = false
    var pos = 0
    while (pos < input.length) {
        if (input[pos].isWhitespace()) {
            if (hasToken) {
                tokens.add(current.toString())
                current.setLength(0)
                hasToken = false
            }
            pos++
            continue
        }
        val match = SHELL_TOKEN_REGEX.matchAt(input, pos) ?: return null
        current.append(decodeShellSegment(match))
        hasToken = true
        pos = match.range.last + 1
    }
    if (hasToken) tokens.add(current.toString())
    return tokens
}

private fun decodeShellSegment(match: MatchResult): String {
    match.groups[1]?.let { return it.value }
    match.groups[2]?.let { return UNESCAPED_DOUBLE_QUOTE.replace(it.value, "$1") }
    return UNESCAPED_BARE.replace(match.groupValues[3], "$1")
}
