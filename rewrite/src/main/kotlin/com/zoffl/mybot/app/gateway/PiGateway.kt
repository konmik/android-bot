package com.zoffl.mybot.app.gateway

import com.zoffl.mybot.app.BuildConfig
import com.zoffl.mybot.app.util.AppDispatchers
import com.zoffl.mybot.app.util.Result
import com.zoffl.mybot.app.util.appJson
import com.zoffl.mybot.app.util.flatMap
import com.zoffl.mybot.app.util.getOrElse
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException

private val RPC_TIMEOUT = BuildConfig.PI_RPC_TIMEOUT_SECONDS.seconds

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
enum class PiRpcMessageType {
    @SerialName("ready") Ready,
    @SerialName("response") Response,
    @SerialName("session") Session,
    @SerialName("message") Message,
}

@Serializable
data class PiRpcHeader(
    val type: PiRpcMessageType,
    val id: String? = null,
)

@Serializable
private data class PiRpcFrame<out T>(
    val success: Boolean = false,
    val error: String? = null,
    val data: T? = null,
)

@Serializable
private data class PiSessionUpdate(val cwd: String, val data: PiSessionState)

@Serializable
private data class PiMessageUpdate(
    val cwd: String,
    val sessionId: String,
    val message: PiMessage,
)

private data class PiRpcPending(
    val requests: Map<String, String?> = emptyMap(),
    val closed: String? = null,
)

class PiGateway(private val host: PiHost, private val dispatchers: AppDispatchers) {
    private val pending = MutableStateFlow(PiRpcPending())
    private val mutableState = MutableStateFlow(PiSessionsState())
    val state = mutableState.asStateFlow()

    init {
        CoroutineScope(dispatchers.io).launch { readMessages() }
    }

    suspend fun openSession(cwd: String): Result<PiSessionState, String> {
        val command = PiRpcCommand(UUID.randomUUID().toString(), PiRpcCommandType.GetState, cwd)
        val session = exchange(command, replyTimeout = RPC_TIMEOUT)
            .flatMap { decodeReply<PiSessionState>(it) }
            .getOrElse { return Result.Failure(it) }
        mutableState.update { current ->
            if (cwd in current.byDirectory) current
            else {
                val initial = if (current.error == null) session else session.copy(busy = false)
                current.copy(byDirectory = current.byDirectory + (cwd to initial))
            }
        }
        return Result.Success(session)
    }

    suspend fun prompt(cwd: String, message: String): Result<Unit, String> {
        val command = PiRpcCommand(UUID.randomUUID().toString(), PiRpcCommandType.Prompt, cwd, message)
        return exchange(command, replyTimeout = Duration.INFINITE).flatMap { decodeReply<Unit>(it) }
    }

    private suspend fun exchange(command: PiRpcCommand, replyTimeout: Duration): Result<String, String> {
        host.awaitRunning().getOrElse { return Result.Failure(it) }
        registerRequest(command.id).getOrElse { return Result.Failure(it) }
        try {
            sendCommand(command).getOrElse { return Result.Failure(it) }
            return awaitReply(command.id, replyTimeout)
        } finally {
            unregisterRequest(command.id)
        }
    }

    private fun registerRequest(id: String): Result<Unit, String> {
        val previous = pending.getAndUpdate { current ->
            if (current.closed != null) current
            else current.copy(requests = current.requests + (id to null))
        }
        previous.closed?.let { return Result.Failure(it) }
        return Result.Success(Unit)
    }

    private fun unregisterRequest(id: String) {
        pending.update { it.copy(requests = it.requests - id) }
    }

    private suspend fun sendCommand(command: PiRpcCommand): Result<Unit, String> =
        withTimeoutOrNull(RPC_TIMEOUT) { host.writeLine(appJson.encodeToString(command)) }
            ?: Result.Failure("Could not send the request to Pi in time.")

    private suspend fun awaitReply(id: String, timeout: Duration): Result<String, String> =
        withTimeoutOrNull(timeout) {
            pending.mapNotNull { current ->
                val reply = current.requests[id]
                when {
                    reply != null -> Result.Success(reply)
                    current.closed != null -> Result.Failure(current.closed)
                    else -> null
                }
            }.first()
        } ?: Result.Failure("Pi did not reply in time.")

    private suspend fun readMessages() {
        var error = "The Pi RPC connection closed."
        try {
            while (true) {
                val line = host.readLine().getOrElse {
                    error = it
                    return
                }
                try {
                    dispatchMessage(line)
                } catch (_: SerializationException) {
                    continue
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

    private fun dispatchMessage(line: String) {
        val header = appJson.decodeFromString<PiRpcHeader>(line)
        when (header.type) {
            PiRpcMessageType.Ready -> Unit
            PiRpcMessageType.Response -> header.id?.let { routeReply(it, line) }
            PiRpcMessageType.Session -> {
                val update = appJson.decodeFromString<PiSessionUpdate>(line)
                publishSession(update.cwd, update.data)
            }
            PiRpcMessageType.Message -> routeMessage(appJson.decodeFromString<PiMessageUpdate>(line))
        }
    }

    private fun routeReply(id: String, line: String) {
        pending.update { current ->
            if (id !in current.requests || current.requests[id] != null) current
            else current.copy(requests = current.requests + (id to line))
        }
    }

    private suspend inline fun <reified T> decodeReply(line: String): Result<T, String> = withContext(dispatchers.io) {
        try {
            val frame = appJson.decodeFromString<PiRpcFrame<T>>(line)
            if (frame.success) {
                frame.data?.let { Result.Success(it) }
                    ?: Result.Failure("Pi RPC reply did not contain a payload.")
            } else {
                Result.Failure(frame.error ?: "Pi RPC request failed.")
            }
        } catch (_: SerializationException) {
            Result.Failure("Invalid Pi RPC reply payload.")
        }
    }

    private fun publishSession(cwd: String, session: PiSessionState) {
        mutableState.update { it.copy(byDirectory = it.byDirectory + (cwd to session)) }
    }

    private fun routeMessage(update: PiMessageUpdate) {
        mutableState.update { current ->
            val session = current.byDirectory[update.cwd] ?: return@update current
            if (update.sessionId != session.sessionId || !session.busy) return@update current
            current.copy(byDirectory = current.byDirectory + (update.cwd to session.copy(partial = update.message)))
        }
    }
}
