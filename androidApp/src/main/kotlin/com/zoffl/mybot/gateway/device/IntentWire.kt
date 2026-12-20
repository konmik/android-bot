package com.zoffl.mybot.gateway.device

import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.util.handleFailure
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
            is IntentExtraValue.IntValue -> encoder.encodeInt(value.value)
            is IntentExtraValue.LongValue -> encoder.encodeLong(value.value)
            is IntentExtraValue.DoubleValue -> encoder.encodeDouble(value.value)
        }
    }

    override fun deserialize(decoder: Decoder): IntentExtraValue = when (val tagged = decoder.decodeSerializableValue(WireTaggedIntentExtra.serializer())) {
        WireTaggedIntentExtra.NullValue -> IntentExtraValue.NullValue
        is WireTaggedIntentExtra.Text -> IntentExtraValue.Text(tagged.value)
        is WireTaggedIntentExtra.Flag -> IntentExtraValue.Flag(tagged.value)
        is WireTaggedIntentExtra.IntValue -> IntentExtraValue.IntValue(tagged.value)
        is WireTaggedIntentExtra.LongValue -> IntentExtraValue.LongValue(tagged.value)
        is WireTaggedIntentExtra.DoubleValue -> IntentExtraValue.DoubleValue(tagged.value)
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

fun tagIntentExtrasJson(source: String): String {
    if (!source.contains("\"extras\"")) return source
    val out = StringBuilder(source.length + 64)
    var i = 0
    while (i < source.length) {
        val ch = source[i]
        if (ch == '"') {
            val end = scanJsonStringEnd(source, i)
            if (end < 0) return source
            val token = source.substring(i, end)
            out.append(token)
            i = end
            if (token == "\"extras\"") {
                val colon = skipJsonWhitespace(source, i)
                if (colon < source.length && source[colon] == ':') {
                    val valueStart = skipJsonWhitespace(source, colon + 1)
                    if (valueStart < source.length && source[valueStart] == '{') {
                        val valueEnd = scanJsonObjectEnd(source, valueStart)
                        if (valueEnd > valueStart) {
                            out.append(':')
                            out.append(tagExtrasObject(source.substring(valueStart, valueEnd)))
                            i = valueEnd
                        }
                    }
                }
            }
        } else {
            out.append(ch)
            i++
        }
    }
    return out.toString()
}

private fun tagExtrasObject(obj: String): String {
    val out = StringBuilder(obj.length + 64)
    out.append('{')
    var i = skipJsonWhitespace(obj, 1)
    var first = true
    while (i < obj.length && obj[i] != '}') {
        if (!first) {
            if (obj[i] != ',') return obj
            out.append(',')
            i = skipJsonWhitespace(obj, i + 1)
        }
        first = false
        if (i >= obj.length || obj[i] != '"') return obj
        val keyEnd = scanJsonStringEnd(obj, i)
        if (keyEnd < 0) return obj
        out.append(obj, i, keyEnd)
        val colon = skipJsonWhitespace(obj, keyEnd)
        if (colon >= obj.length || obj[colon] != ':') return obj
        out.append(':')
        val valStart = skipJsonWhitespace(obj, colon + 1)
        if (valStart >= obj.length) return obj
        val next = appendTaggedExtraValue(obj, valStart, out)
        if (next < 0) return obj
        i = skipJsonWhitespace(obj, next)
    }
    if (i >= obj.length || obj[i] != '}') return obj
    out.append('}')
    return out.toString()
}

private fun appendTaggedExtraValue(source: String, start: Int, out: StringBuilder): Int {
    val ch = source[start]
    if (ch == '{' || ch == '[') {
        val end = scanJsonCompoundEnd(source, start)
        if (end < 0) return -1
        out.append(source, start, end)
        return end
    }
    if (ch == '"') {
        val end = scanJsonStringEnd(source, start)
        if (end < 0) return -1
        out.append("""{"type":"string","value":""").append(source, start, end).append('}')
        return end
    }
    var end = start
    while (end < source.length && source[end] !in charArrayOf(',', '}', ']', ' ', '\t', '\r', '\n')) end++
    val literal = source.substring(start, end)
    val tagged = when {
        literal == "null" -> """{"type":"null"}"""
        literal == "true" || literal == "false" -> """{"type":"bool","value":$literal}"""
        literal.toIntOrNull() != null -> """{"type":"int","value":$literal}"""
        literal.toLongOrNull() != null -> """{"type":"long","value":$literal}"""
        literal.toDoubleOrNull()?.isFinite() == true -> """{"type":"double","value":$literal}"""
        else -> return -1
    }
    out.append(tagged)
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
        when (source[i]) {
            '"' -> {
                val end = scanJsonStringEnd(source, i)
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

fun topLevelJsonKeys(obj: String): Set<String>? {
    val start = skipJsonWhitespace(obj, 0)
    if (start >= obj.length || obj[start] != '{') return null
    val keys = mutableSetOf<String>()
    var i = skipJsonWhitespace(obj, start + 1)
    var first = true
    while (i < obj.length && obj[i] != '}') {
        if (!first) {
            if (obj[i] != ',') return null
            i = skipJsonWhitespace(obj, i + 1)
        }
        first = false
        if (i >= obj.length || obj[i] != '"') return null
        val keyEnd = scanJsonStringEnd(obj, i)
        if (keyEnd < 0) return null
        val key = try { appJson.decodeFromString<String>(obj.substring(i, keyEnd)) } catch (_: SerializationException) { return null }
        keys.add(key)
        val colon = skipJsonWhitespace(obj, keyEnd)
        if (colon >= obj.length || obj[colon] != ':') return null
        val valStart = skipJsonWhitespace(obj, colon + 1)
        val valEnd = scanJsonValueEnd(obj, valStart)
        if (valEnd < 0) return null
        i = skipJsonWhitespace(obj, valEnd)
    }
    return if (i < obj.length && obj[i] == '}') keys else null
}

fun extractTopLevelJsonField(obj: String, targetKey: String): String? {
    val start = skipJsonWhitespace(obj, 0)
    if (start >= obj.length || obj[start] != '{') return null
    var i = skipJsonWhitespace(obj, start + 1)
    var first = true
    while (i < obj.length && obj[i] != '}') {
        if (!first) {
            if (obj[i] != ',') return null
            i = skipJsonWhitespace(obj, i + 1)
        }
        first = false
        if (i >= obj.length || obj[i] != '"') return null
        val keyEnd = scanJsonStringEnd(obj, i)
        if (keyEnd < 0) return null
        val key = try { appJson.decodeFromString<String>(obj.substring(i, keyEnd)) } catch (_: SerializationException) { return null }
        val colon = skipJsonWhitespace(obj, keyEnd)
        if (colon >= obj.length || obj[colon] != ':') return null
        val valStart = skipJsonWhitespace(obj, colon + 1)
        val valEnd = scanJsonValueEnd(obj, valStart)
        if (valEnd < 0) return null
        if (key == targetKey) return obj.substring(valStart, valEnd)
        i = skipJsonWhitespace(obj, valEnd)
    }
    return null
}

fun extractJsonArrayElements(array: String): List<String>? {
    val start = skipJsonWhitespace(array, 0)
    if (start >= array.length || array[start] != '[') return null
    val elements = mutableListOf<String>()
    var i = skipJsonWhitespace(array, start + 1)
    var first = true
    while (i < array.length && array[i] != ']') {
        if (!first) {
            if (array[i] != ',') return null
            i = skipJsonWhitespace(array, i + 1)
        }
        first = false
        val valEnd = scanJsonValueEnd(array, i)
        if (valEnd < 0) return null
        elements.add(array.substring(i, valEnd))
        i = skipJsonWhitespace(array, valEnd)
    }
    return if (i < array.length && array[i] == ']') elements else null
}

private fun scanJsonValueEnd(source: String, start: Int): Int {
    if (start >= source.length) return -1
    return when (source[start]) {
        '"' -> scanJsonStringEnd(source, start)
        '{', '[' -> scanJsonCompoundEnd(source, start)
        else -> {
            var end = start
            while (end < source.length && source[end] !in charArrayOf(',', '}', ']', ' ', '\t', '\r', '\n')) end++
            if (end > start) end else -1
        }
    }
}
