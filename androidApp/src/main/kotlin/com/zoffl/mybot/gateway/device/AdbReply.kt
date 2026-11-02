package com.zoffl.mybot.gateway.device

import com.zoffl.mybot.result.Result
import com.zoffl.mybot.serialization.primitive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

fun decodeAdbReply(value: JsonObject): Result<JsonObject, DeviceError> {
    val failure = value["error"]?.jsonObject
        ?: return Result.Success(value["result"]?.jsonObject ?: buildJsonObject {})
    val details = (failure["details"] as? JsonObject)
        ?: JsonObject(failure.filterKeys { it != "code" && it != "message" }).takeIf { it.isNotEmpty() }
    return Result.Failure(DeviceError(
        failure.primitive("code")?.contentOrNull ?: "hidden_launch_failed",
        failure.primitive("message")?.contentOrNull ?: "Hidden app control failed.",
        details,
    ))
}
