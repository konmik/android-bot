package com.zoffl.mybot.app.gateway

import com.zoffl.mybot.app.util.Result
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable

@Serializable
data class PiSessionState(
    val sessionId: String,
    val sessionName: String? = null,
    val sessionFile: String? = null,
    val messages: List<PiMessage> = emptyList(),
    val partial: PiMessage? = null,
    val busy: Boolean = false,
)

@Serializable
data class PiMessage(
    val role: String,
    val content: List<PiMessageContent>,
    val timestamp: Long? = null,
    val stopReason: String? = null,
    val errorMessage: String? = null,
    val toolCallId: String? = null,
    val toolName: String? = null,
    val isError: Boolean? = null,
)

@Serializable
data class PiMessageContent(
    val type: String,
    val text: String? = null,
    val thinking: String? = null,
    val id: String? = null,
    val name: String? = null,
    val mimeType: String? = null,
    val data: String? = null,
)

data class PiSessionsState(
    val byDirectory: Map<String, PiSessionState> = emptyMap(),
    val error: String? = null,
)

class PiGateway(private val rpc: PiRpcConnection) {
    val state: StateFlow<PiSessionsState> = rpc.state

    suspend fun getSessionState(cwd: String): Result<PiSessionState, String> =
        rpc.getSessionState(cwd)

    suspend fun prompt(cwd: String, message: String): Result<Unit, String> = rpc.prompt(cwd, message)
}
