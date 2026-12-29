package com.zoffl.android.bot.gateway.runtime

import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.appJson
import com.zoffl.android.bot.util.captureResult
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
    val args = decodeToolArguments(arguments) ?: return null
    val target = extractCommandTarget(name, args)?.takeIf(String::isNotBlank) ?: return null
    return buildToolCallDetails(name, target)
}

private fun decodeToolArguments(arguments: String?): WireCommandToolArguments? {
    if (arguments.isNullOrBlank()) return null
    val parsed = captureResult("Invalid tool arguments.") {
        appJson.decodeFromString<WireCommandToolArguments>(arguments)
    }
    return (parsed as? Result.Success)?.value
}

private fun buildToolCallDetails(name: String, target: String): ChatToolCallDetails =
    if (name == "bash") parseControlCommand(target) ?: ChatToolCallDetails.Command(target)
    else ChatToolCallDetails.Command(target)

private fun extractCommandTarget(name: String, args: WireCommandToolArguments): String? = when (name) {
    "read", "write", "edit" -> extractBaseFileName(args.path)
    "bash" -> args.command
    "find", "grep" -> args.pattern
    "ls" -> args.path
    else -> null
}

private fun extractBaseFileName(path: String?): String? =
    path?.substringAfterLast('/')?.substringAfterLast('\\')

private fun parseControlCommand(command: String): ChatToolCallDetails? {
    val tokens = splitShellTokens(command) ?: return null
    val scriptIndex = controlScriptIndex(tokens)
    if (!isControlScriptToken(tokens.getOrNull(scriptIndex))) return null
    val subcommand = tokens.getOrNull(scriptIndex + 1) ?: return null
    return parseControlSubcommand(subcommand, tokens.subList(scriptIndex + 2, tokens.size))
}

private fun controlScriptIndex(tokens: List<String>): Int =
    if (isNodeToken(tokens.firstOrNull())) 1 else 0

private fun isNodeToken(token: String?): Boolean =
    token != null && (token == "node" || token.endsWith("/node"))

private fun isControlScriptToken(token: String?): Boolean =
    token != null && (token == "control.mjs" || token.endsWith("/control.mjs"))

private fun parseControlSubcommand(subcommand: String, rest: List<String>): ChatToolCallDetails? = when (subcommand) {
    "apps" -> ChatToolCallDetails.PhoneApps
    "screenshot" -> ChatToolCallDetails.Phone(emptyList(), includesScreenshot = true)
    "tap" -> parseTapSubcommand(rest)
    "press" -> parsePressSubcommand(rest)
    "batch" -> parseBatchSubcommand(rest)
    else -> parseStaticControlSubcommand(subcommand)
}

private fun parseTapSubcommand(rest: List<String>): ChatToolCallDetails.Phone =
    ChatToolCallDetails.Phone(
        listOf(PhoneToolAction.Tap(parseTapLocation(rest.getOrNull(0)?.toDoubleOrNull(), rest.getOrNull(1)?.toDoubleOrNull()))),
        includesScreenshot = false,
    )

private fun parsePressSubcommand(rest: List<String>): ChatToolCallDetails.Phone =
    ChatToolCallDetails.Phone(
        listOf(PhoneToolAction.Press(rest.firstOrNull { !it.startsWith("-") }.orEmpty())),
        includesScreenshot = false,
    )

private fun parseStaticControlSubcommand(subcommand: String): ChatToolCallDetails.Phone? =
    STATIC_CONTROL_ACTIONS[subcommand]?.let { ChatToolCallDetails.Phone(listOf(it), includesScreenshot = false) }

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
        index += when {
            token == "--timeout-ms" -> 2
            token.startsWith("--") -> 1
            else -> return token
        }
    }
    return null
}

fun parseScreenshotSize(output: String?): ScreenshotSize? {
    val result = decodeControlResult(output) ?: return null
    val metrics = extractScreenshotMetrics(result)
    return toPositiveScreenshotSize(metrics.width, metrics.height)
}

private fun decodeControlResult(output: String?): WireControlResult? {
    if (output.isNullOrBlank()) return null
    val trimmed = output.trim()
    val decoded = decodeControlOutput(trimmed) ?: decodeLastLine(trimmed)
    return decoded?.result
}

private fun extractScreenshotMetrics(result: WireControlResult): WireScreenshotMetrics =
    result.results.lastOrNull { it.command == "screenshot" }?.result
        ?: WireScreenshotMetrics(result.width, result.height)

private fun toPositiveScreenshotSize(width: Float?, height: Float?): ScreenshotSize? {
    if (width == null || height == null) return null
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
            hasToken = flushShellToken(tokens, current, hasToken)
            pos++
        } else {
            val match = SHELL_TOKEN_REGEX.matchAt(input, pos) ?: return null
            current.append(decodeShellSegment(match))
            hasToken = true
            pos = match.range.last + 1
        }
    }
    flushShellToken(tokens, current, hasToken)
    return tokens
}

private fun flushShellToken(tokens: MutableList<String>, current: StringBuilder, hasToken: Boolean): Boolean {
    if (!hasToken) return false
    tokens.add(current.toString())
    current.setLength(0)
    return false
}

private fun decodeShellSegment(match: MatchResult): String {
    match.groups[1]?.let { return it.value }
    match.groups[2]?.let { return UNESCAPED_DOUBLE_QUOTE.replace(it.value, "$1") }
    return UNESCAPED_BARE.replace(match.groupValues[3], "$1")
}
