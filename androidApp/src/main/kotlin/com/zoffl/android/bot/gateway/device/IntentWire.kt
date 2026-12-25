package com.zoffl.android.bot.gateway.device

import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.appJson
import com.zoffl.android.bot.util.handleFailure
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

@Serializable
private sealed interface WireTaggedIntentExtra {
    @Serializable @SerialName("null") data object NullValue : WireTaggedIntentExtra
    @Serializable @SerialName("string") data class Text(val value: String) : WireTaggedIntentExtra
    @Serializable @SerialName("bool") data class Flag(val value: Boolean) : WireTaggedIntentExtra
    @Serializable @SerialName("int") data class IntValue(val value: Int) : WireTaggedIntentExtra
    @Serializable @SerialName("long") data class LongValue(val value: Long) : WireTaggedIntentExtra
    @Serializable @SerialName("double") data class DoubleValue(val value: Double) : WireTaggedIntentExtra
}

@OptIn(ExperimentalSerializationApi::class)
object IntentExtraValueSerializer : KSerializer<IntentExtraValue> {
    override val descriptor = WireTaggedIntentExtra.serializer().descriptor

    override fun serialize(encoder: Encoder, value: IntentExtraValue) {
        when (value) {
            IntentExtraValue.NullValue -> encoder.encodeNull()
            is IntentExtraValue.Text -> encoder.encodeString(value.value)
            is IntentExtraValue.Flag -> encoder.encodeBoolean(value.value)
            else -> serializeNumber(encoder, value)
        }
    }

    private fun serializeNumber(encoder: Encoder, value: IntentExtraValue) {
        if (value is IntentExtraValue.IntValue) encoder.encodeInt(value.value)
        else serializeWideNumber(encoder, value)
    }

    private fun serializeWideNumber(encoder: Encoder, value: IntentExtraValue) {
        if (value is IntentExtraValue.LongValue) encoder.encodeLong(value.value)
        else serializeDouble(encoder, value)
    }

    private fun serializeDouble(encoder: Encoder, value: IntentExtraValue) {
        if (value is IntentExtraValue.DoubleValue) encoder.encodeDouble(value.value)
    }

    override fun deserialize(decoder: Decoder): IntentExtraValue =
        fromTaggedExtra(decoder.decodeSerializableValue(WireTaggedIntentExtra.serializer()))

    private fun fromTaggedExtra(tagged: WireTaggedIntentExtra): IntentExtraValue = when (tagged) {
        WireTaggedIntentExtra.NullValue -> IntentExtraValue.NullValue
        is WireTaggedIntentExtra.Text -> IntentExtraValue.Text(tagged.value)
        is WireTaggedIntentExtra.Flag -> IntentExtraValue.Flag(tagged.value)
        else -> fromTaggedNumber(tagged)
    }

    private fun fromTaggedNumber(tagged: WireTaggedIntentExtra): IntentExtraValue = when (tagged) {
        is WireTaggedIntentExtra.IntValue -> IntentExtraValue.IntValue(tagged.value)
        is WireTaggedIntentExtra.LongValue -> IntentExtraValue.LongValue(tagged.value)
        is WireTaggedIntentExtra.DoubleValue -> IntentExtraValue.DoubleValue(tagged.value)
        else -> IntentExtraValue.NullValue
    }
}

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class WireIntentSpec(
    @EncodeDefault(EncodeDefault.Mode.NEVER) val uri: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val action: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val data: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val type: String? = null,
    @SerialName("package") @EncodeDefault(EncodeDefault.Mode.NEVER) val packageName: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val component: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val categories: List<String>? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val extras: Map<String, @Serializable(with = IntentExtraValueSerializer::class) IntentExtraValue>? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val mode: String? = null,
)

fun toWireIntentSpec(spec: IntentLaunchSpec, mode: String? = null): WireIntentSpec = WireIntentSpec(
    uri = spec.uri,
    action = spec.action,
    data = spec.data,
    type = spec.type,
    packageName = spec.packageName,
    component = spec.component,
    categories = spec.categories.takeIf { it.isNotEmpty() },
    extras = spec.extras.takeIf { it.isNotEmpty() },
    mode = mode,
)

fun fromWireIntentSpec(wire: WireIntentSpec): Result<IntentLaunchSpec, DeviceError> {
    val spec = IntentLaunchSpec(
        uri = wire.uri,
        action = wire.action,
        data = wire.data,
        type = wire.type,
        packageName = wire.packageName,
        component = wire.component,
        categories = wire.categories.orEmpty(),
        extras = wire.extras.orEmpty(),
    )
    DeviceActions.validateIntent(spec).handleFailure { return Result.Failure(it) }
    return Result.Success(spec)
}

private val jsonValueDelimiters = setOf(',', '}', ']', ' ', '\t', '\r', '\n')
private val compoundDeltas = mapOf('{' to 1, '[' to 1, '}' to -1, ']' to -1)

private data class JsonObjectEntry(val key: String, val valueStart: Int, val valueEnd: Int, val nextIndex: Int)

private fun hasCharAt(source: String, index: Int, expected: Char): Boolean =
    index < source.length && source[index] == expected

private fun isBeforeClosing(source: String, index: Int, closing: Char): Boolean =
    index < source.length && source[index] != closing

private fun findOpeningToken(source: String, token: Char): Int {
    val start = skipJsonWhitespace(source, 0)
    return if (hasCharAt(source, start, token)) skipJsonWhitespace(source, start + 1) else -1
}

private fun consumeCommaIfNeeded(source: String, index: Int, first: Boolean): Int {
    if (first) return index
    if (!hasCharAt(source, index, ',')) return -1
    return skipJsonWhitespace(source, index + 1)
}

fun tagIntentExtrasJson(source: String): String {
    if (!source.contains("\"extras\"")) return source
    val out = StringBuilder(source.length + 64)
    var i = 0
    while (i < source.length) {
        i = appendNextExtrasToken(source, i, out)
        if (i < 0) return source
    }
    return out.toString()
}

private fun appendNextExtrasToken(source: String, start: Int, out: StringBuilder): Int {
    val ch = source[start]
    if (ch != '"') {
        out.append(ch)
        return start + 1
    }
    val end = scanJsonStringEnd(source, start)
    if (end < 0) return -1
    val token = source.substring(start, end)
    out.append(token)
    if (token != "\"extras\"") return end
    return appendTaggedExtrasAfterKey(source, end, out)
}

private fun appendTaggedExtrasAfterKey(source: String, afterKey: Int, out: StringBuilder): Int {
    val valueStart = findObjectValueAfterColon(source, afterKey)
    if (valueStart < 0) return afterKey
    val valueEnd = scanJsonObjectEnd(source, valueStart)
    if (valueEnd <= valueStart) return afterKey
    out.append(':')
    out.append(tagExtrasObject(source.substring(valueStart, valueEnd)))
    return valueEnd
}

private fun findObjectValueAfterColon(source: String, start: Int): Int {
    val colon = skipJsonWhitespace(source, start)
    if (!hasCharAt(source, colon, ':')) return -1
    val valueStart = skipJsonWhitespace(source, colon + 1)
    return if (hasCharAt(source, valueStart, '{')) valueStart else -1
}

private fun tagExtrasObject(obj: String): String {
    val out = StringBuilder(obj.length + 64)
    out.append('{')
    val end = appendTaggedExtrasEntries(obj, skipJsonWhitespace(obj, 1), out)
    return finalizeTaggedExtras(obj, end, out)
}

private fun appendTaggedExtrasEntries(obj: String, start: Int, out: StringBuilder): Int {
    var i = start
    var first = true
    while (isBeforeClosing(obj, i, '}')) {
        i = appendNextTaggedExtra(obj, i, first, out)
        if (i < 0) return -1
        first = false
    }
    return i
}

private fun appendNextTaggedExtra(obj: String, index: Int, first: Boolean, out: StringBuilder): Int {
    val entryStart = consumeExtrasComma(obj, index, first, out)
    if (entryStart < 0) return -1
    return appendTaggedExtraEntry(obj, entryStart, out)
}

private fun finalizeTaggedExtras(obj: String, end: Int, out: StringBuilder): String {
    if (end < 0) return obj
    return finishTaggedExtrasObject(obj, end, out)
}

private fun finishTaggedExtrasObject(obj: String, end: Int, out: StringBuilder): String {
    if (!hasCharAt(obj, end, '}')) return obj
    out.append('}')
    return out.toString()
}

private fun consumeExtrasComma(obj: String, index: Int, first: Boolean, out: StringBuilder): Int {
    if (first) return index
    if (!hasCharAt(obj, index, ',')) return -1
    out.append(',')
    return skipJsonWhitespace(obj, index + 1)
}

private fun appendTaggedExtraEntry(obj: String, start: Int, out: StringBuilder): Int {
    val valStart = appendKeyAndColon(obj, start, out)
    if (valStart < 0 || valStart >= obj.length) return -1
    val next = appendTaggedExtraValue(obj, valStart, out)
    if (next < 0) return -1
    return skipJsonWhitespace(obj, next)
}

private fun appendKeyAndColon(obj: String, start: Int, out: StringBuilder): Int {
    if (!hasCharAt(obj, start, '"')) return -1
    val keyEnd = scanJsonStringEnd(obj, start)
    if (keyEnd < 0) return -1
    out.append(obj, start, keyEnd)
    val colon = skipJsonWhitespace(obj, keyEnd)
    if (!hasCharAt(obj, colon, ':')) return -1
    out.append(':')
    return skipJsonWhitespace(obj, colon + 1)
}

private fun appendTaggedExtraValue(source: String, start: Int, out: StringBuilder): Int {
    val ch = source[start]
    if (ch == '{' || ch == '[') return appendCompoundExtra(source, start, out)
    if (ch == '"') return appendStringExtra(source, start, out)
    return appendLiteralExtra(source, start, out)
}

private fun appendCompoundExtra(source: String, start: Int, out: StringBuilder): Int {
    val end = scanJsonCompoundEnd(source, start)
    if (end < 0) return -1
    out.append(source, start, end)
    return end
}

private fun appendStringExtra(source: String, start: Int, out: StringBuilder): Int {
    val end = scanJsonStringEnd(source, start)
    if (end < 0) return -1
    out.append("""{"type":"string","value":""").append(source, start, end).append('}')
    return end
}

private fun appendLiteralExtra(source: String, start: Int, out: StringBuilder): Int {
    val end = scanJsonLiteralEnd(source, start)
    val tagged = tagExtraLiteral(source.substring(start, end)) ?: return -1
    out.append(tagged)
    return end
}

private val staticExtraLiterals = mapOf(
    "null" to """{"type":"null"}""",
    "true" to """{"type":"bool","value":true}""",
    "false" to """{"type":"bool","value":false}""",
)

private fun tagExtraLiteral(literal: String): String? =
    staticExtraLiterals[literal] ?: tagNumericLiteral(literal)

private fun tagNumericLiteral(literal: String): String? = when {
    literal.toIntOrNull() != null -> """{"type":"int","value":$literal}"""
    literal.toLongOrNull() != null -> """{"type":"long","value":$literal}"""
    isFiniteDouble(literal) -> """{"type":"double","value":$literal}"""
    else -> null
}

private fun isFiniteDouble(literal: String): Boolean {
    val parsed = literal.toDoubleOrNull() ?: return false
    return parsed.isFinite()
}

private fun scanJsonLiteralEnd(source: String, start: Int): Int {
    var end = start
    while (end < source.length && source[end] !in jsonValueDelimiters) end++
    return end
}

fun skipJsonWhitespace(source: String, start: Int): Int {
    var i = start
    while (i < source.length && source[i].isWhitespace()) i++
    return i
}

fun scanJsonStringEnd(source: String, start: Int): Int {
    var i = start + 1
    while (i < source.length) {
        val c = source[i]
        if (c == '\\') i += 2
        else if (c == '"') return i + 1
        else i++
    }
    return -1
}

fun scanJsonObjectEnd(source: String, start: Int): Int =
    if (start < source.length && source[start] == '{') scanJsonCompoundEnd(source, start) else -1

fun scanJsonCompoundEnd(source: String, start: Int): Int {
    var depth = 0
    var i = start
    while (i < source.length) {
        val ch = source[i]
        val delta = compoundDepthDelta(ch)
        depth += delta
        i = advanceCompoundIndex(source, i, ch)
        if (i < 0) return -1
        if (isCompoundClosed(delta, depth)) return i
    }
    return -1
}

private fun compoundDepthDelta(ch: Char): Int = compoundDeltas[ch] ?: 0

private fun advanceCompoundIndex(source: String, index: Int, ch: Char): Int =
    if (ch == '"') scanJsonStringEnd(source, index) else index + 1

private fun isCompoundClosed(delta: Int, depth: Int): Boolean = delta < 0 && depth == 0

private fun decodeJsonStringKey(obj: String, start: Int, end: Int): String? = try {
    appJson.decodeFromString<String>(obj.substring(start, end))
} catch (_: SerializationException) {
    null
}

private fun scanNextJsonObjectEntry(obj: String, index: Int, first: Boolean): JsonObjectEntry? {
    val entryStart = consumeCommaIfNeeded(obj, index, first)
    if (entryStart < 0) return null
    return scanJsonObjectEntry(obj, entryStart)
}

private fun scanJsonObjectEntry(obj: String, start: Int): JsonObjectEntry? {
    if (!hasCharAt(obj, start, '"')) return null
    val keyEnd = scanJsonStringEnd(obj, start)
    if (keyEnd < 0) return null
    val key = decodeJsonStringKey(obj, start, keyEnd) ?: return null
    return scanJsonEntryValue(obj, key, keyEnd)
}

private fun scanJsonEntryValue(obj: String, key: String, keyEnd: Int): JsonObjectEntry? {
    val colon = skipJsonWhitespace(obj, keyEnd)
    if (!hasCharAt(obj, colon, ':')) return null
    val valStart = skipJsonWhitespace(obj, colon + 1)
    val valEnd = scanJsonValueEnd(obj, valStart)
    if (valEnd < 0) return null
    return JsonObjectEntry(key, valStart, valEnd, skipJsonWhitespace(obj, valEnd))
}

fun topLevelJsonKeys(obj: String): Set<String>? {
    var i = findOpeningToken(obj, '{')
    if (i < 0) return null
    val keys = mutableSetOf<String>()
    var first = true
    while (isBeforeClosing(obj, i, '}')) {
        val entry = scanNextJsonObjectEntry(obj, i, first) ?: return null
        first = false
        keys.add(entry.key)
        i = entry.nextIndex
    }
    return if (hasCharAt(obj, i, '}')) keys else null
}

fun extractTopLevelJsonField(obj: String, targetKey: String): String? {
    var i = findOpeningToken(obj, '{')
    if (i < 0) return null
    var first = true
    while (isBeforeClosing(obj, i, '}')) {
        val entry = scanNextJsonObjectEntry(obj, i, first) ?: return null
        first = false
        if (entry.key == targetKey) return obj.substring(entry.valueStart, entry.valueEnd)
        i = entry.nextIndex
    }
    return null
}

private fun appendNextJsonArrayElement(
    array: String,
    index: Int,
    first: Boolean,
    elements: MutableList<String>,
): Int {
    val start = consumeCommaIfNeeded(array, index, first)
    if (start < 0) return -1
    val valEnd = scanJsonValueEnd(array, start)
    if (valEnd < 0) return -1
    elements.add(array.substring(start, valEnd))
    return skipJsonWhitespace(array, valEnd)
}

fun extractJsonArrayElements(array: String): List<String>? {
    val start = findOpeningToken(array, '[')
    if (start < 0) return null
    return scanJsonArrayElements(array, start)
}

private fun scanJsonArrayElements(array: String, start: Int): List<String>? {
    val elements = mutableListOf<String>()
    val end = appendJsonArrayElements(array, start, elements)
    return finalizeJsonArrayElements(array, end, elements)
}

private fun appendJsonArrayElements(array: String, start: Int, elements: MutableList<String>): Int {
    var i = start
    var first = true
    while (isBeforeClosing(array, i, ']')) {
        i = appendNextJsonArrayElement(array, i, first, elements)
        if (i < 0) return -1
        first = false
    }
    return i
}

private fun finalizeJsonArrayElements(array: String, end: Int, elements: List<String>): List<String>? =
    if (end < 0) null else finishJsonArrayElements(array, end, elements)

private fun finishJsonArrayElements(array: String, end: Int, elements: List<String>): List<String>? =
    if (hasCharAt(array, end, ']')) elements else null

private fun scanJsonValueEnd(source: String, start: Int): Int {
    if (start >= source.length) return -1
    val ch = source[start]
    if (ch == '"') return scanJsonStringEnd(source, start)
    if (ch == '{' || ch == '[') return scanJsonCompoundEnd(source, start)
    return scanNonEmptyLiteralEnd(source, start)
}

private fun scanNonEmptyLiteralEnd(source: String, start: Int): Int {
    val end = scanJsonLiteralEnd(source, start)
    return if (end > start) end else -1
}
