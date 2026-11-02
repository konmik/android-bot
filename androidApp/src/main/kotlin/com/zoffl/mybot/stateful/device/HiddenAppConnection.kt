package com.zoffl.mybot.stateful.device

import com.zoffl.mybot.result.Result
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import com.zoffl.mybot.gateway.device.DeviceError

interface HiddenAppConnection {
    val state: StateFlow<AdbConnectionState>
    fun registerTargetEvents(events: AdbTargetEvents)
    fun requireConnected(): Result<Unit, DeviceError>
    suspend fun rpc(owner: String, operation: String, args: JsonObject = buildJsonObject {}): Result<JsonObject, DeviceError>
    fun disconnectTransport(reconnect: Boolean = true, expectedGeneration: Long? = null)
}
