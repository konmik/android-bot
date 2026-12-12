package com.zoffl.mybot.gateway.runtime

import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.map
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

fun decodeSessionEvent(line: String): Result<SessionEvent, String> {
    val element = captureResult({ it.message ?: "Could not read the session event." }) { appJson.parseToJsonElement(line).jsonObject }.getOrElse { return Result.Failure(it) }
    return decodeSessionEvent(element)
}

fun Flow<Result<SessionEvent, String>>.encodeSessionFrames(): Flow<Result<JsonObject, String>> = map { frame ->
    frame.map { appJson.encodeToJsonElement(SessionEvent.serializer(), it).jsonObject }
}
