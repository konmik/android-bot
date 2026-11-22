package com.zoffl.mybot.gateway.device

import com.zoffl.mybot.util.Result
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull

fun decodeAdbReply(value: JsonObject): Result<JsonObject, DeviceError> {
    val failure = value["error"]
    if (failure == null) {
        if ((value["ok"] as? JsonPrimitive)?.booleanOrNull == false) return malformedReply()
        val result = value["result"] ?: return Result.Success(buildJsonObject {})
        return if (result is JsonObject) Result.Success(result) else malformedReply()
    }
    if (failure !is JsonObject) return malformedReply()
    val details = (failure["details"] as? JsonObject)
        ?: JsonObject(failure.filterKeys { it != "code" && it != "message" }).takeIf { it.isNotEmpty() }
    return Result.Failure(DeviceError(
        (failure["code"] as? JsonPrimitive)?.contentOrNull ?: "hidden_launch_failed",
        (failure["message"] as? JsonPrimitive)?.contentOrNull ?: "Hidden app control failed.",
        details,
    ))
}

private fun malformedReply() = Result.Failure(DeviceError("adb_failed", "Invalid Android debugging response."))
