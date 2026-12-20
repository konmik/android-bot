package com.zoffl.mybot.gateway.device

import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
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

fun validateHiddenLaunchReply(source: String): Result<Long, DeviceError> {
    val displayId = readFlexibleInt(
        { appJson.decodeFromString<WireDisplayIdInt>(source).displayId },
        { appJson.decodeFromString<WireDisplayIdText>(source).displayId },
    ) ?: return Result.Failure(DeviceError("hidden_launch_failed", "Android did not return a hidden display."))
    readFlexibleInt(
        { appJson.decodeFromString<WireTaskIdInt>(source).taskId },
        { appJson.decodeFromString<WireTaskIdText>(source).taskId },
    ) ?: return Result.Failure(DeviceError("hidden_launch_failed", "Android did not return an app task."))
    if (displayId <= 0) return Result.Failure(DeviceError("hidden_launch_failed", "Android did not create a hidden display."))
    val generation = readFlexibleLong(
        { appJson.decodeFromString<WireGenerationLong>(source).generation },
        { appJson.decodeFromString<WireGenerationText>(source).generation },
    )?.takeIf { it > 0 }
        ?: return Result.Failure(DeviceError("hidden_launch_failed", "Android did not return a hidden display generation."))
    return Result.Success(generation)
}

fun validateHiddenLaunchEnvelope(source: String): Result<Long, DeviceError> {
    val displayId = readFlexibleInt(
        { appJson.decodeFromString<WireAdbResultEnvelope<WireDisplayIdInt>>(source).result?.displayId },
        { appJson.decodeFromString<WireAdbResultEnvelope<WireDisplayIdText>>(source).result?.displayId },
    ) ?: return Result.Failure(DeviceError("hidden_launch_failed", "Android did not return a hidden display."))
    readFlexibleInt(
        { appJson.decodeFromString<WireAdbResultEnvelope<WireTaskIdInt>>(source).result?.taskId },
        { appJson.decodeFromString<WireAdbResultEnvelope<WireTaskIdText>>(source).result?.taskId },
    ) ?: return Result.Failure(DeviceError("hidden_launch_failed", "Android did not return an app task."))
    if (displayId <= 0) return Result.Failure(DeviceError("hidden_launch_failed", "Android did not create a hidden display."))
    val generation = readFlexibleLong(
        { appJson.decodeFromString<WireAdbResultEnvelope<WireGenerationLong>>(source).result?.generation },
        { appJson.decodeFromString<WireAdbResultEnvelope<WireGenerationText>>(source).result?.generation },
    )?.takeIf { it > 0 }
        ?: return Result.Failure(DeviceError("hidden_launch_failed", "Android did not return a hidden display generation."))
    return Result.Success(generation)
}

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
