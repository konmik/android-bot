package com.zoffl.android.bot.gateway.device

import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.appJson
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.getOrElse
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

@Serializable(with = ExplicitStringSerializer::class)
data class ExplicitString(val value: String)

@Serializable(with = ExplicitBooleanSerializer::class)
data class ExplicitBoolean(val value: Boolean)

@Serializable(with = ExplicitIntSerializer::class)
data class ExplicitInt(val value: Int)

@Serializable(with = ExplicitLongSerializer::class)
data class ExplicitLong(val value: Long)

@Serializable(with = ExplicitFloatSerializer::class)
data class ExplicitFloat(val value: Float)

@Serializable(with = ExplicitStringListSerializer::class)
data class ExplicitStringList(val value: List<String>)

@Serializable(with = ExplicitExtrasSerializer::class)
data class ExplicitExtras(val value: Map<String, IntentExtraValue>)

val ABSENT_STRING = ExplicitString("")
val ABSENT_BOOLEAN = ExplicitBoolean(false)
val ABSENT_INT = ExplicitInt(0)
val ABSENT_LONG = ExplicitLong(0L)
val ABSENT_FLOAT = ExplicitFloat(0f)
val ABSENT_STRING_LIST = ExplicitStringList(emptyList())
val ABSENT_EXTRAS = ExplicitExtras(emptyMap())

fun ExplicitString.orNull(): String? = if (this === ABSENT_STRING) null else value
fun ExplicitBoolean.orNull(): Boolean? = if (this === ABSENT_BOOLEAN) null else value
fun ExplicitInt.orNull(): Int? = if (this === ABSENT_INT) null else value
fun ExplicitLong.orNull(): Long? = if (this === ABSENT_LONG) null else value
fun ExplicitFloat.orNull(): Float? = if (this === ABSENT_FLOAT) null else value
fun ExplicitStringList.orNull(): List<String>? = if (this === ABSENT_STRING_LIST) null else value
fun ExplicitExtras.orNull(): Map<String, IntentExtraValue>? = if (this === ABSENT_EXTRAS) null else value

object ExplicitStringSerializer : KSerializer<ExplicitString> {
    override val descriptor = PrimitiveSerialDescriptor("ExplicitString", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: ExplicitString) = encoder.encodeString(value.value)
    override fun deserialize(decoder: Decoder): ExplicitString = ExplicitString(decoder.decodeString())
}

object ExplicitBooleanSerializer : KSerializer<ExplicitBoolean> {
    override val descriptor = PrimitiveSerialDescriptor("ExplicitBoolean", PrimitiveKind.BOOLEAN)
    override fun serialize(encoder: Encoder, value: ExplicitBoolean) = encoder.encodeBoolean(value.value)
    override fun deserialize(decoder: Decoder): ExplicitBoolean = ExplicitBoolean(decoder.decodeBoolean())
}

object ExplicitIntSerializer : KSerializer<ExplicitInt> {
    override val descriptor = PrimitiveSerialDescriptor("ExplicitInt", PrimitiveKind.INT)
    override fun serialize(encoder: Encoder, value: ExplicitInt) = encoder.encodeInt(value.value)
    override fun deserialize(decoder: Decoder): ExplicitInt = ExplicitInt(decoder.decodeInt())
}

object ExplicitLongSerializer : KSerializer<ExplicitLong> {
    override val descriptor = PrimitiveSerialDescriptor("ExplicitLong", PrimitiveKind.LONG)
    override fun serialize(encoder: Encoder, value: ExplicitLong) = encoder.encodeLong(value.value)
    override fun deserialize(decoder: Decoder): ExplicitLong = ExplicitLong(decoder.decodeLong())
}

object ExplicitFloatSerializer : KSerializer<ExplicitFloat> {
    override val descriptor = PrimitiveSerialDescriptor("ExplicitFloat", PrimitiveKind.FLOAT)
    override fun serialize(encoder: Encoder, value: ExplicitFloat) = encoder.encodeFloat(value.value)
    override fun deserialize(decoder: Decoder): ExplicitFloat = ExplicitFloat(decoder.decodeFloat())
}

object ExplicitStringListSerializer : KSerializer<ExplicitStringList> {
    private val delegate = ListSerializer(String.serializer())
    override val descriptor = delegate.descriptor
    override fun serialize(encoder: Encoder, value: ExplicitStringList) = encoder.encodeSerializableValue(delegate, value.value)
    override fun deserialize(decoder: Decoder): ExplicitStringList = ExplicitStringList(decoder.decodeSerializableValue(delegate))
}

object ExplicitExtrasSerializer : KSerializer<ExplicitExtras> {
    private val delegate = MapSerializer(String.serializer(), IntentExtraValueSerializer)
    override val descriptor = delegate.descriptor
    override fun serialize(encoder: Encoder, value: ExplicitExtras) = encoder.encodeSerializableValue(delegate, value.value)
    override fun deserialize(decoder: Decoder): ExplicitExtras = ExplicitExtras(decoder.decodeSerializableValue(delegate))
}

@Serializable
private data class WireStrictIntentArgs(
    val uri: ExplicitString = ABSENT_STRING,
    val action: ExplicitString = ABSENT_STRING,
    val data: ExplicitString = ABSENT_STRING,
    val type: ExplicitString = ABSENT_STRING,
    @SerialName("package") val packageName: ExplicitString = ABSENT_STRING,
    val component: ExplicitString = ABSENT_STRING,
    val categories: ExplicitStringList = ABSENT_STRING_LIST,
    val extras: ExplicitExtras = ABSENT_EXTRAS,
)

private val selectorFields = setOf("ref", "text", "description", "resourceId", "until")

fun isValidDeviceRequestTimeout(timeoutMs: Long): Boolean = timeoutMs in 1..120_000

fun rejectDeviceSelectorFields(keys: Set<String>): Result<Unit, DeviceError> {
    if (hasDeviceSelectorField(keys)) {
        return Result.Failure(DeviceError("disabled", "Selectors are disabled. Use screenshot coordinates."))
    }
    return Result.Success(Unit)
}

private fun hasDeviceSelectorField(keys: Set<String>): Boolean {
    for (field in selectorFields) {
        if (field in keys) return true
    }
    return false
}

fun isQuotedDeviceJsonField(objJson: String, key: String): Boolean {
    val value = extractTopLevelJsonField(objJson, key) ?: return false
    return value.startsWith('"')
}

fun rejectQuotedDeviceField(objJson: String, vararg keys: String): Result<Unit, DeviceError> {
    for (key in keys) {
        if (isQuotedDeviceJsonField(objJson, key)) return invalidDeviceArgument("Invalid $key")
    }
    return Result.Success(Unit)
}

fun invalidDeviceArgument(message: String): Result.Failure<DeviceError> =
    Result.Failure(DeviceError("invalid_arguments", message))

fun decodeDeviceIntentSpecJson(argsJson: String): Result<IntentLaunchSpec, DeviceError> {
    val tagged = tagIntentExtrasJson(argsJson)
    val wire = captureResult({ DeviceError("invalid_arguments", "Invalid intent arguments.") }) {
        appJson.decodeFromString<WireStrictIntentArgs>(tagged)
    }.getOrElse { return Result.Failure(it) }
    return fromWireIntentSpec(
        WireIntentSpec(
            uri = wire.uri.orNull(),
            action = wire.action.orNull(),
            data = wire.data.orNull(),
            type = wire.type.orNull(),
            packageName = wire.packageName.orNull(),
            component = wire.component.orNull(),
            categories = wire.categories.orNull(),
            extras = wire.extras.orNull(),
        ),
    )
}
