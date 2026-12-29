package com.zoffl.android.bot.gateway.runtime

import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.appJson
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

fun decodeSessionEvent(line: String): Result<DecodedWireEvent, String> =
    decodeSessionHostEvent(hostEventEnvelope(line))

fun HostCommand<*>.toJsonObject(): JsonObject =
    appJson.parseToJsonElement(encodeEnvelope("test")).jsonObject.getValue("command").jsonObject

fun hostEventEnvelope(event: JsonObject, sessionId: String = "test"): String =
    """{"sessionId":${appJson.encodeToString(sessionId)},"event":$event}"""

fun hostEventEnvelope(event: String, sessionId: String = "test"): String =
    """{"sessionId":${appJson.encodeToString(sessionId)},"event":$event}"""
