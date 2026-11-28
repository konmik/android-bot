package com.zoffl.mybot.app.gateway

import com.zoffl.mybot.app.BuildConfig
import com.zoffl.mybot.app.util.AppDispatchers
import com.zoffl.mybot.app.util.Result
import com.zoffl.mybot.app.util.appJson
import com.zoffl.mybot.app.util.flatMap
import com.zoffl.mybot.app.util.getOrElse
import com.zoffl.mybot.app.util.map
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
    @SerialName("cancel_prompt") CancelPrompt,
}

@Serializable
private data class PiRpcCommand(
    val id: String,
    val type: PiRpcCommandType,
    val cwd: String,
    val message: String? = null,
    val promptId: String? = null,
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
private data class PiWireMessageContent(
    val type: String,
    val text: String? = null,
    val name: String? = null,
)

@Serializable
private data class PiWireMessage(
    val role: String,
    val content: List<PiWireMessageContent>,
    val errorMessage: String? = null,
    val toolName: String? = null,
)

@Serializable
private data class PiWireSessionState(
    val sessionId: String,
    val messages: List<PiWireMessage> = emptyList(),
    val partial: PiWireMessage? = null,
    val busy: Boolean = false,
    val prompt: PiPromptState? = null,
)

@Serializable
private data class PiSessionUpdate(val cwd: String, val data: PiWireSessionState)

@Serializable
private data class PiMessageUpdate(
    val cwd: String,
    val sessionId: String,
    val message: PiWireMessage,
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
        val session = exchange(command)
            .flatMap { decodeReply<PiWireSessionState>(it) }
            .map { it.toDomain() }
            .getOrElse { return Result.Failure(it) }
        mutableState.update { current ->
            if (cwd in current.byDirectory) current
            else {
                val initial = if (current.error == null) session else session.withoutActivePrompt()
                current.copy(byDirectory = current.byDirectory + (cwd to initial))
            }
        }
        return Result.Success(session)
    }

    suspend fun prompt(cwd: String, message: String): Result<String, String> {
        val command = PiRpcCommand(UUID.randomUUID().toString(), PiRpcCommandType.Prompt, cwd, message = message)
        return exchange(command).flatMap { decodeReply<Unit>(it) }.map { command.id }
    }

    suspend fun cancelPrompt(cwd: String, promptId: String): Result<Unit, String> {
        val command = PiRpcCommand(UUID.randomUUID().toString(), PiRpcCommandType.CancelPrompt, cwd, promptId = promptId)
        return exchange(command).flatMap { decodeReply<Unit>(it) }
    }

    private suspend fun exchange(command: PiRpcCommand): Result<String, String> {
        host.awaitRunning().getOrElse { return Result.Failure(it) }
        registerRequest(command.id).getOrElse { return Result.Failure(it) }
        try {
            sendCommand(command).getOrElse { return Result.Failure(it) }
            return awaitReply(command.id)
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

    private suspend fun awaitReply(id: String): Result<String, String> =
        withTimeoutOrNull(RPC_TIMEOUT) {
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
                    session.withoutActivePrompt()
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
                publishSession(update.cwd, update.data.toDomain())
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
        val message = update.message.toDomain()
        mutableState.update { current ->
            val session = current.byDirectory[update.cwd] ?: return@update current
            if (update.sessionId != session.sessionId || !session.busy) return@update current
            current.copy(byDirectory = current.byDirectory + (update.cwd to session.copy(partial = message)))
        }
    }
}

private fun PiSessionState.withoutActivePrompt(): PiSessionState =
    copy(busy = false, prompt = prompt as? PiPromptState.Finished)

private fun PiWireSessionState.toDomain(): PiSessionState = PiSessionState(
    sessionId = sessionId,
    messages = messages.map { it.toDomain() },
    partial = partial?.toDomain(),
    busy = busy,
    prompt = prompt,
)

private fun PiWireMessage.toDomain(): PiMessage = PiMessage(
    role = when (role) {
        "user" -> PiMessageRole.User
        "assistant" -> PiMessageRole.Assistant
        "system" -> PiMessageRole.System
        "toolResult" -> PiMessageRole.ToolResult(toolName)
        else -> PiMessageRole.Other
    },
    parts = content.mapNotNull { part ->
        when (part.type) {
            "text" -> part.text?.takeUnless { it.isBlank() }?.let(PiMessagePart::Text)
            "toolCall" -> part.name?.let(PiMessagePart::ToolCall)
            "image" -> PiMessagePart.Image
            else -> null
        }
    },
    errorMessage = errorMessage?.takeUnless { it.isBlank() },
)
