package com.zoffl.mybot.gateway.device

import com.zoffl.mybot.result.Result
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject

@Serializable
data class DeviceRequest(
    val id: String,
    val owner: String,
    val command: String,
    val args: JsonObject = buildJsonObject {},
    val timeoutMs: Long = 10_000,
)

@Serializable
data class DeviceResponse(
    val id: String,
    val ok: Boolean,
    val result: JsonElement? = null,
    val error: DeviceError? = null,
)

@Serializable
data class DeviceError(val code: String, val message: String, val details: JsonElement? = null)

interface DeviceBackend {
    fun forget(owner: String) = Unit
    suspend fun execute(owner: String, command: String, args: JsonObject): Result<JsonElement, DeviceError>
}
