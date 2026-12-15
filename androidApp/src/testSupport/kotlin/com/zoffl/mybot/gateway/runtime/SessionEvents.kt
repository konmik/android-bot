package com.zoffl.mybot.gateway.runtime

import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import kotlinx.serialization.json.jsonObject

fun decodeSessionEvent(line: String): Result<DecodedWireEvent, String> {
    val element = captureResult({ it.message ?: "Could not read the session event." }) { appJson.parseToJsonElement(line).jsonObject }.getOrElse { return Result.Failure(it) }
    return decodeSessionWireEvent(element)
}
