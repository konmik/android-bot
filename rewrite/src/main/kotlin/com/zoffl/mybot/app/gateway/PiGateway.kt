package com.zoffl.mybot.app.gateway

import com.zoffl.mybot.app.util.Result
import kotlinx.serialization.Serializable

@Serializable
data class PiSessionState(
    val sessionId: String,
    val sessionName: String? = null,
    val sessionFile: String? = null,
)

class PiGateway(private val rpc: PiRpcConnection) {
    suspend fun getSessionState(cwd: String): Result<PiSessionState, String> =
        rpc.request<PiSessionState>("get_state", cwd)
}
