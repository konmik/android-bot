package com.zoffl.mybot.gateway.device

import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import kotlinx.serialization.Serializable

@Serializable
private data class WireAdbError(val code: String? = null, val message: String? = null)

@Serializable
private data class WireAdbResultObject(val unused: Unit? = null)

private val ABSENT_ADB_ERROR = WireAdbError(code = "\u0000absent")
private val ABSENT_ADB_RESULT = WireAdbResultObject()

@Serializable
private data class WireAdbReplyFrame(
    val ok: Boolean? = null,
    val result: WireAdbResultObject? = ABSENT_ADB_RESULT,
    val error: WireAdbError? = ABSENT_ADB_ERROR,
)

@Serializable
data class WireAdbResultEnvelope<T>(val result: T? = null)

fun decodeAdbReply(source: String): Result<String, DeviceError> {
    val frame = captureResult({ malformedReply().error }) {
        appJson.decodeFromString<WireAdbReplyFrame>(source)
    }.getOrElse { return Result.Failure(it) }
    if (frame.error === ABSENT_ADB_ERROR) {
        if (frame.ok == false || frame.result == null) return malformedReply()
        return Result.Success(source)
    }
    val failure = frame.error ?: return malformedReply()
    return Result.Failure(
        DeviceError(
            failure.code ?: "hidden_launch_failed",
            failure.message ?: "Hidden app control failed.",
        ),
    )
}

private fun malformedReply() = Result.Failure(DeviceError("adb_failed", "Invalid Android debugging response."))
