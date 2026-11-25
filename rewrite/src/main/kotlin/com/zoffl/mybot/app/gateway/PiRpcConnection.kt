package com.zoffl.mybot.app.gateway

import com.zoffl.mybot.app.util.AppDispatchers
import com.zoffl.mybot.app.util.Result
import com.zoffl.mybot.app.util.appJson
import com.zoffl.mybot.app.util.getOrElse
import java.util.UUID
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException

private val RESPONSE_TIMEOUT = 15.seconds

@Serializable
private enum class PiRpcCommandType {
    @SerialName("get_state") GetState,
    @SerialName("prompt") Prompt,
}

@Serializable
private data class PiRpcCommand(
    val id: String,
    val type: PiRpcCommandType,
    val cwd: String,
    val message: String? = null,
)

@Serializable
private enum class PiRpcMessageType {
    @SerialName("response") Response,
    @SerialName("session") Session,
    @SerialName("message") Message,
}

@Serializable
private data class PiRpcFrame(
    val type: PiRpcMessageType,
    val id: String? = null,
    val cwd: String? = null,
    val sessionId: String? = null,
    val success: Boolean = false,
    val error: String? = null,
    val data: PiSessionState? = null,
    val message: PiMessage? = null,
)

private data class PiRpcRequest(
    val command: PiRpcCommand,
    val reply: Result<PiSessionState?, String>? = null,
)

private data class PiRpcPending(
    val requests: Map<String, PiRpcRequest> = emptyMap(),
    val closed: String? = null,
)

class PiRpcConnection(private val host: PiHost, dispatchers: AppDispatchers) {
    private val pending = MutableStateFlow(PiRpcPending())
    private val mutableState = MutableStateFlow(PiSessionsState())
    val state = mutableState.asStateFlow()

    init {
        CoroutineScope(dispatchers.io).launch { readMessages() }
    }

    suspend fun getSessionState(cwd: String): Result<PiSessionState, String> {
        val command = PiRpcCommand(UUID.randomUUID().toString(), PiRpcCommandType.GetState, cwd)
        val session = exchange(command).getOrElse { return Result.Failure(it) }
        return if (session == null) Result.Failure("Pi did not return session state.") else Result.Success(session)
    }

    suspend fun prompt(cwd: String, message: String): Result<Unit, String> {
        val command = PiRpcCommand(UUID.randomUUID().toString(), PiRpcCommandType.Prompt, cwd, message)
        return when (val reply = exchange(command)) {
            is Result.Success -> Result.Success(Unit)
            is Result.Failure -> reply
        }
    }

    private suspend fun exchange(command: PiRpcCommand): Result<PiSessionState?, String> {
        host.awaitRunning().getOrElse { return Result.Failure(it) }
        val previous = pending.getAndUpdate { current ->
            if (current.closed != null) current
            else current.copy(requests = current.requests + (command.id to PiRpcRequest(command)))
        }
        previous.closed?.let { return Result.Failure(it) }
        try {
            val sent = withTimeoutOrNull(RESPONSE_TIMEOUT) { host.writeLine(appJson.encodeToString(command)) }
                ?: return Result.Failure("Could not send the request to Pi in time.")
            sent.getOrElse { return Result.Failure(it) }
            if (command.type == PiRpcCommandType.Prompt) return awaitReply(command.id)
            return withTimeoutOrNull(RESPONSE_TIMEOUT) { awaitReply(command.id) }
                ?: Result.Failure("Pi did not reply in time.")
        } finally {
            pending.update { it.copy(requests = it.requests - command.id) }
        }
    }

    private suspend fun awaitReply(id: String): Result<PiSessionState?, String> = pending.mapNotNull { current ->
        current.requests[id]?.reply ?: current.closed?.let { Result.Failure(it) }
    }.first()

    private suspend fun readMessages() {
        var error = "The Pi RPC connection closed."
        try {
            while (true) {
                val line = host.readLine().getOrElse {
                    error = it
                    return
                }
                val frame = try {
                    appJson.decodeFromString<PiRpcFrame>(line)
                } catch (_: SerializationException) {
                    continue
                }
                when (frame.type) {
                    PiRpcMessageType.Response -> routeReply(frame)
                    PiRpcMessageType.Session -> {
                        val cwd = frame.cwd ?: continue
                        val session = frame.data ?: continue
                        publishSession(cwd, session)
                    }
                    PiRpcMessageType.Message -> routeMessage(frame)
                }
            }
        } finally {
            mutableState.update { current ->
                current.copy(error = error, byDirectory = current.byDirectory.mapValues { (_, session) ->
                    session.copy(busy = false)
                })
            }
            pending.update { it.copy(closed = error) }
        }
    }

    private fun routeReply(frame: PiRpcFrame) {
        val id = frame.id ?: return
        val request = pending.value.requests[id]?.takeIf { it.reply == null } ?: return
        val reply = if (frame.success) Result.Success(frame.data) else Result.Failure(frame.error ?: "Pi RPC request failed.")
        if (reply is Result.Success && request.command.type == PiRpcCommandType.GetState) {
            reply.value?.let { publishSession(request.command.cwd, it) }
        }
        pending.update { current ->
            if (id !in current.requests) current
            else current.copy(requests = current.requests + (id to request.copy(reply = reply)))
        }
    }

    private fun publishSession(cwd: String, session: PiSessionState) {
        mutableState.update { it.copy(byDirectory = it.byDirectory + (cwd to session)) }
    }

    private fun routeMessage(frame: PiRpcFrame) {
        val cwd = frame.cwd ?: return
        val message = frame.message ?: return
        mutableState.update { current ->
            val session = current.byDirectory[cwd] ?: return@update current
            if (frame.sessionId != session.sessionId || !session.busy) return@update current
            current.copy(byDirectory = current.byDirectory + (cwd to session.copy(partial = message)))
        }
    }
}
