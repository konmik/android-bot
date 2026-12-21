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
    val target = nonBlankStringOrNull(extractor((parsed as Result.Success).value)) ?: return null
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

private fun nonBlankStringOrNull(value: String?): String? =
    if (value != null && value.isNotBlank()) value else null

private fun formatPhoneCoord(value: Double): String =
    if (value % 1.0 == 0.0 && value in Long.MIN_VALUE.toDouble()..Long.MAX_VALUE.toDouble()) value.toLong().toString()
    else value.toString()
