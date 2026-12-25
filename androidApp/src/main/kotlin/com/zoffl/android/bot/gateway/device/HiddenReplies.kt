package com.zoffl.android.bot.gateway.device

import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.appJson
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.getOrElse
import kotlinx.serialization.Serializable

@Serializable
private data class WireDisplayIdInt(val displayId: Int? = null)

@Serializable
private data class WireDisplayIdText(val displayId: String? = null)

@Serializable
private data class WireTaskIdInt(val taskId: Int? = null)

@Serializable
private data class WireTaskIdText(val taskId: String? = null)

@Serializable
private data class WireGenerationLong(val generation: Long? = null)

@Serializable
private data class WireGenerationText(val generation: String? = null)

@Serializable
private data class WireUnlockBool(val unlocked: Boolean? = null)

@Serializable
private data class WireUnlockText(val unlocked: String? = null)

private fun readFlexibleInt(intDecode: () -> Int?, textDecode: () -> String?): Int? =
    captureResult({}) { intDecode() }.getOrElse { null }
        ?: captureResult({}) { textDecode()?.toIntOrNull() }.getOrElse { null }

private fun readFlexibleLong(longDecode: () -> Long?, textDecode: () -> String?): Long? =
    captureResult({}) { longDecode() }.getOrElse { null }
        ?: captureResult({}) { textDecode()?.toLongOrNull() }.getOrElse { null }

private fun readUnlockFlag(boolDecode: () -> Boolean?, textDecode: () -> String?): Boolean {
    val text = captureResult({}) { textDecode() }
    if (text is Result.Success && text.value != null) return text.value == "true"
    return captureResult({}) { boolDecode() == true }.getOrElse { false }
}

private fun hiddenLaunchFailure(message: String): Result.Failure<DeviceError> =
    Result.Failure(DeviceError("hidden_launch_failed", message))

private fun validateHiddenLaunchValues(
    displayId: Int?,
    taskId: Int?,
    generation: Long?,
): Result<Long, DeviceError> {
    if (displayId == null) return hiddenLaunchFailure("Android did not return a hidden display.")
    if (taskId == null) return hiddenLaunchFailure("Android did not return an app task.")
    if (displayId <= 0) return hiddenLaunchFailure("Android did not create a hidden display.")
    return validateHiddenGeneration(generation)
}

private fun validateHiddenGeneration(generation: Long?): Result<Long, DeviceError> =
    if (generation != null && generation > 0) Result.Success(generation)
    else hiddenLaunchFailure("Android did not return a hidden display generation.")

fun validateHiddenLaunchReply(source: String): Result<Long, DeviceError> = validateHiddenLaunchValues(
    displayId = readFlexibleInt(
        { appJson.decodeFromString<WireDisplayIdInt>(source).displayId },
        { appJson.decodeFromString<WireDisplayIdText>(source).displayId },
    ),
    taskId = readFlexibleInt(
        { appJson.decodeFromString<WireTaskIdInt>(source).taskId },
        { appJson.decodeFromString<WireTaskIdText>(source).taskId },
    ),
    generation = readFlexibleLong(
        { appJson.decodeFromString<WireGenerationLong>(source).generation },
        { appJson.decodeFromString<WireGenerationText>(source).generation },
    ),
)

fun validateHiddenLaunchEnvelope(source: String): Result<Long, DeviceError> = validateHiddenLaunchValues(
    displayId = readFlexibleInt(
        { appJson.decodeFromString<WireAdbResultEnvelope<WireDisplayIdInt>>(source).result?.displayId },
        { appJson.decodeFromString<WireAdbResultEnvelope<WireDisplayIdText>>(source).result?.displayId },
    ),
    taskId = readFlexibleInt(
        { appJson.decodeFromString<WireAdbResultEnvelope<WireTaskIdInt>>(source).result?.taskId },
        { appJson.decodeFromString<WireAdbResultEnvelope<WireTaskIdText>>(source).result?.taskId },
    ),
    generation = readFlexibleLong(
        { appJson.decodeFromString<WireAdbResultEnvelope<WireGenerationLong>>(source).result?.generation },
        { appJson.decodeFromString<WireAdbResultEnvelope<WireGenerationText>>(source).result?.generation },
    ),
)

fun validateScreenUnlockReply(source: String): Result<Unit, DeviceError> {
    if (!readUnlockFlag(
            { appJson.decodeFromString<WireUnlockBool>(source).unlocked },
            { appJson.decodeFromString<WireUnlockText>(source).unlocked },
        )
    ) return Result.Failure(DeviceError("screen_unlock_failed", "Screen unlock was not confirmed."))
    return Result.Success(Unit)
}

fun validateScreenUnlockEnvelope(source: String): Result<Unit, DeviceError> {
    if (!readUnlockFlag(
            { appJson.decodeFromString<WireAdbResultEnvelope<WireUnlockBool>>(source).result?.unlocked },
            { appJson.decodeFromString<WireAdbResultEnvelope<WireUnlockText>>(source).result?.unlocked },
        )
    ) return Result.Failure(DeviceError("screen_unlock_failed", "Screen unlock was not confirmed."))
    return Result.Success(Unit)
}
