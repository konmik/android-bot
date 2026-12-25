package com.zoffl.android.bot.gateway.runtime

import com.zoffl.android.bot.util.appJson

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

fun normalizeSessionSnapshotJson(source: String): String {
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
