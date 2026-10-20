package com.zoffl.mybot.device

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject

@Serializable
internal data class DeviceRequest(
    val id: String,
    val owner: String,
    val command: String,
    val args: JsonObject = buildJsonObject {},
    val timeoutMs: Long = 10_000,
)

@Serializable
internal data class DeviceResponse(
    val id: String,
    val ok: Boolean,
    val result: JsonElement? = null,
    val error: DeviceError? = null,
)

@Serializable
internal data class DeviceError(val code: String, val message: String, val details: JsonElement? = null)

class DeviceFailure(val code: String, message: String, val details: JsonElement? = null) : Exception(message)

interface DeviceBackend {
    fun forget(owner: String) = Unit
    suspend fun execute(owner: String, command: String, args: JsonObject): JsonElement
}
