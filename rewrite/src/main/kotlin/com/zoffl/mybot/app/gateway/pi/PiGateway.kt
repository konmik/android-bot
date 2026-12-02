package com.zoffl.mybot.app.gateway.pi

import com.zoffl.mybot.app.BuildConfig
import com.zoffl.mybot.app.util.AppDispatchers
import com.zoffl.mybot.app.util.Result
import com.zoffl.mybot.app.util.appJson
import com.zoffl.mybot.app.util.flatMap
import com.zoffl.mybot.app.util.getOrElse
import com.zoffl.mybot.app.util.map
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException

private val RPC_TIMEOUT = BuildConfig.PI_RPC_TIMEOUT_SECONDS.seconds

sealed interface PiSessionEvent {
    data class Ready(val session: PiSessionState) : PiSessionEvent
    data class OpenFailed(val error: String) : PiSessionEvent
    data class Disconnected(val error: String, val session: PiSessionState? = null) : PiSessionEvent
}

data class PiSessionState(
    val sessionId: String,
    val messages: List<PiMessage> = emptyList(),
    val isBusy: Boolean = false,
    val prompt: PiPromptState? = null,
)

sealed interface PiPromptState {
    data class Running(val id: String) : PiPromptState
    data class Stopping(val id: String) : PiPromptState
    data class Finished(val id: String, val error: String? = null) : PiPromptState
}

sealed interface PiMessageRole {
    data object User : PiMessageRole
    data object Assistant : PiMessageRole
    data object System : PiMessageRole
    data class ToolResult(val toolName: String?) : PiMessageRole
    data object Other : PiMessageRole
}

sealed interface PiMessagePart {
    data class Text(val text: String) : PiMessagePart
    data class ToolCall(val name: String) : PiMessagePart
    data object Image : PiMessagePart
}

data class PiMessage(
    val role: PiMessageRole,
    val parts: List<PiMessagePart>,
    val errorMessage: String? = null,
)

@Serializable
private enum class PiRpcCommandType {
    @SerialName("get_state") GetState,
    @SerialName("prompt") Prompt,
    @SerialName("cancel_prompt") CancelPrompt,
    @SerialName("close_session") CloseSession,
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
private enum class PiRpcMessageType {
    @SerialName("ready") Ready,
    @SerialName("response") Response,
    @SerialName("session") Session,
    @SerialName("message") Message,
}

@Serializable
private data class PiRpcHeader(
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
private sealed interface PiWirePromptState {
    @Serializable
    @SerialName("running")
    data class Running(val id: String) : PiWirePromptState

    @Serializable
    @SerialName("stopping")
    data class Stopping(val id: String) : PiWirePromptState

    @Serializable
    @SerialName("finished")
    data class Finished(val id: String, val error: String? = null) : PiWirePromptState
}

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
    val prompt: PiWirePromptState? = null,
)

@Serializable
private data class PiSessionUpdate(val cwd: String, val data: PiWireSessionState)

@Serializable
private data class PiMessageUpdate(
    val cwd: String,
    val sessionId: String,
    val message: PiWireMessage,
)

private data class PendingRpcRequests(
    val requests: Map<String, String?> = emptyMap(),
    val closed: String? = null,
)

private data class RawSession(
    val sessionId: String,
    val messages: List<PiMessage>,
    val partial: PiMessage?,
    val isBusy: Boolean,
    val prompt: PiPromptState?,
)

private data class GatewaySessions(
    val sessions: Map<String, RawSession> = emptyMap(),
    val observers: Map<String, Int> = emptyMap(),
    val openedDirectories: Set<String> = emptySet(),
    val connectionError: String? = null,
)

class PiGateway(private val process: PiHostProcess, private val dispatchers: AppDispatchers) {
    private val pending = MutableStateFlow(PendingRpcRequests())
    private val sessions = MutableStateFlow(GatewaySessions())
    private val directoryLocks = ConcurrentHashMap<String, Mutex>()

    init {
        CoroutineScope(dispatchers.io).launch { readHostMessages() }
    }

    fun observeSession(workingDirectory: String): Flow<PiSessionEvent> = flow {
        registerObserver(workingDirectory)
        try {
            val openResult = ensureSessionOpen(workingDirectory)
            emitAll(sessionEvents(workingDirectory, openResult))
        } finally {
            withContext(NonCancellable) {
                unregisterObserver(workingDirectory)
            }
        }
    }

    suspend fun startPrompt(workingDirectory: String, message: String): Result<String, String> {
        val command = PiRpcCommand(UUID.randomUUID().toString(), PiRpcCommandType.Prompt, workingDirectory, message = message)
        return sendAndAwaitReply(command).flatMap { decodeReply<Unit>(it) }.map { command.id }
    }

    suspend fun cancelPrompt(workingDirectory: String, promptId: String): Result<Unit, String> {
        val command = PiRpcCommand(UUID.randomUUID().toString(), PiRpcCommandType.CancelPrompt, workingDirectory, promptId = promptId)
        return sendAndAwaitReply(command).flatMap { decodeReply<Unit>(it) }
    }

    private fun registerObserver(workingDirectory: String) {
        sessions.update { it.withObserver(workingDirectory) }
    }

    private suspend fun ensureSessionOpen(workingDirectory: String): Result<Unit, String> =
        withDirectoryLock(workingDirectory) {
            val current = sessions.value
            when {
                current.connectionError != null -> Result.Failure(current.connectionError)
                workingDirectory in current.sessions -> Result.Success(Unit)
                else -> process.awaitReady().flatMap { openSession(workingDirectory) }
            }
        }

    private fun sessionEvents(
        workingDirectory: String,
        openResult: Result<Unit, String>,
    ): Flow<PiSessionEvent> = sessions
        .mapNotNull { it.toSessionEvent(workingDirectory, openResult) }
        .distinctUntilChanged()

    private suspend fun openSession(workingDirectory: String): Result<Unit, String> {
        sessions.update { current ->
            current.copy(openedDirectories = current.openedDirectories + workingDirectory)
        }
        val command = PiRpcCommand(UUID.randomUUID().toString(), PiRpcCommandType.GetState, workingDirectory)
        val raw = sendAndAwaitReply(command)
            .flatMap { decodeReply<PiWireSessionState>(it) }
            .map { it.toRaw() }
            .getOrElse { return Result.Failure(it) }
        sessions.update { it.withInitialSession(workingDirectory, raw) }
        return Result.Success(Unit)
    }

    private suspend fun unregisterObserver(workingDirectory: String) {
        withDirectoryLock(workingDirectory) {
            val previous = sessions.getAndUpdate { it.withoutObserver(workingDirectory) }
            if (shouldCloseSession(previous, workingDirectory)) {
                closeSession(workingDirectory)
            }
        }
    }

    private fun shouldCloseSession(previous: GatewaySessions, workingDirectory: String): Boolean {
        val wasLastObserver = (previous.observers[workingDirectory] ?: 0) == 1
        val hadHostSession = workingDirectory in previous.openedDirectories || workingDirectory in previous.sessions
        return wasLastObserver && hadHostSession && sessions.value.connectionError == null
    }

    private suspend fun closeSession(workingDirectory: String) {
        sendAndAwaitReply(PiRpcCommand(UUID.randomUUID().toString(), PiRpcCommandType.CloseSession, workingDirectory))
    }

    private suspend inline fun <T> withDirectoryLock(workingDirectory: String, action: () -> T): T =
        directoryLocks.computeIfAbsent(workingDirectory) { Mutex() }.withLock { action() }

    private suspend fun sendAndAwaitReply(command: PiRpcCommand): Result<String, String> {
        process.awaitReady().getOrElse { return Result.Failure(it) }
        registerRequest(command.id).getOrElse { return Result.Failure(it) }
        try {
            sendCommand(command).getOrElse { return Result.Failure(it) }
            return awaitReply(command.id)
        } finally {
            unregisterRequest(command.id)
        }
    }

    private fun registerRequest(requestId: String): Result<Unit, String> {
        val previous = pending.getAndUpdate { current ->
            if (current.closed != null) current
            else current.copy(requests = current.requests + (requestId to null))
        }
        previous.closed?.let { return Result.Failure(it) }
        return Result.Success(Unit)
    }

    private fun unregisterRequest(requestId: String) {
        pending.update { it.copy(requests = it.requests - requestId) }
    }

    private suspend fun sendCommand(command: PiRpcCommand): Result<Unit, String> =
        withTimeoutOrNull(RPC_TIMEOUT) { process.writeLine(appJson.encodeToString(command)) }
            ?: Result.Failure("Could not send the request to Pi in time.")

    private suspend fun awaitReply(requestId: String): Result<String, String> =
        withTimeoutOrNull(RPC_TIMEOUT) {
            pending.mapNotNull { current ->
                val reply = current.requests[requestId]
                when {
                    reply != null -> Result.Success(reply)
                    current.closed != null -> Result.Failure(current.closed)
                    else -> null
                }
            }.first()
        } ?: Result.Failure("Pi did not reply in time.")

    private suspend fun readHostMessages() {
        var error = "The Pi RPC connection closed."
        try {
            while (true) {
                val line = process.readLine().getOrElse {
                    error = it
                    return
                }
                try {
                    handleIncomingLine(line)
                } catch (_: SerializationException) {
                    continue
                }
            }
        } finally {
            pending.update { it.copy(closed = error) }
            sessions.update { current ->
                current.copy(
                    connectionError = error,
                    sessions = current.sessions.mapValues { (_, session) -> session.withoutActivePrompt() },
                )
            }
        }
    }

    private fun handleIncomingLine(line: String) {
        val header = appJson.decodeFromString<PiRpcHeader>(line)
        when (header.type) {
            PiRpcMessageType.Ready -> Unit
            PiRpcMessageType.Response -> header.id?.let { deliverReply(it, line) }
            PiRpcMessageType.Session -> {
                val update = appJson.decodeFromString<PiSessionUpdate>(line)
                sessions.update { current ->
                    if ((current.observers[update.cwd] ?: 0) == 0) {
                        current
                    } else {
                        current.copy(sessions = current.sessions + (update.cwd to update.data.toRaw()))
                    }
                }
            }
            PiRpcMessageType.Message -> {
                val update = appJson.decodeFromString<PiMessageUpdate>(line)
                sessions.update { current ->
                    val session = current.sessions[update.cwd]
                    if ((current.observers[update.cwd] ?: 0) == 0 || session == null || update.sessionId != session.sessionId || !session.isBusy) {
                        current
                    } else {
                        current.copy(
                            sessions = current.sessions + (update.cwd to session.copy(partial = update.message.toDomain())),
                        )
                    }
                }
            }
        }
    }

    private fun deliverReply(requestId: String, line: String) {
        pending.update { current ->
            if (requestId !in current.requests || current.requests[requestId] != null) current
            else current.copy(requests = current.requests + (requestId to line))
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
}

private fun PiWireSessionState.toRaw(): RawSession = RawSession(
    sessionId = sessionId,
    messages = messages.map { it.toDomain() },
    partial = partial?.toDomain(),
    isBusy = busy,
    prompt = prompt?.toDomain(),
)

private fun PiWirePromptState.toDomain(): PiPromptState = when (this) {
    is PiWirePromptState.Running -> PiPromptState.Running(id)
    is PiWirePromptState.Stopping -> PiPromptState.Stopping(id)
    is PiWirePromptState.Finished -> PiPromptState.Finished(id, error)
}

private enum class WirePartKind {
    Text,
    ToolCall,
    Image,
}

private val WIRE_ROLES: Map<String, PiMessageRole> = mapOf(
    "user" to PiMessageRole.User,
    "assistant" to PiMessageRole.Assistant,
    "system" to PiMessageRole.System,
)

private val WIRE_PART_KINDS: Map<String, WirePartKind> = mapOf(
    "text" to WirePartKind.Text,
    "toolCall" to WirePartKind.ToolCall,
    "image" to WirePartKind.Image,
)

private fun PiWireMessage.toDomain(): PiMessage = PiMessage(
    role = toRole(),
    parts = content.mapNotNull { it.toDomain() },
    errorMessage = nonBlank(errorMessage),
)

private fun PiWireMessageContent.toDomain(): PiMessagePart? = when (WIRE_PART_KINDS[type]) {
    WirePartKind.Text -> nonBlank(text)?.let(PiMessagePart::Text)
    WirePartKind.ToolCall -> name?.let(PiMessagePart::ToolCall)
    WirePartKind.Image -> PiMessagePart.Image
    null -> null
}

private fun PiWireMessage.toRole(): PiMessageRole =
    if (role == "toolResult") PiMessageRole.ToolResult(toolName)
    else WIRE_ROLES[role] ?: PiMessageRole.Other

private fun nonBlank(value: String?): String? = value?.takeUnless { it.isBlank() }

private fun RawSession.toSnapshot(): PiSessionState = PiSessionState(
    sessionId = sessionId,
    messages = if (partial != null) messages + partial else messages,
    isBusy = isBusy,
    prompt = prompt,
)

private fun RawSession.withoutActivePrompt(): RawSession =
    copy(isBusy = false, prompt = prompt as? PiPromptState.Finished)

private fun GatewaySessions.withObserver(workingDirectory: String): GatewaySessions {
    val count = observers[workingDirectory] ?: 0
    return copy(observers = observers + (workingDirectory to (count + 1)))
}

private fun GatewaySessions.withoutObserver(workingDirectory: String): GatewaySessions {
    val count = observers[workingDirectory] ?: 0
    return if (count <= 1) {
        copy(
            observers = observers - workingDirectory,
            sessions = sessions - workingDirectory,
            openedDirectories = openedDirectories - workingDirectory,
        )
    } else {
        copy(observers = observers + (workingDirectory to (count - 1)))
    }
}

private fun GatewaySessions.withInitialSession(
    workingDirectory: String,
    raw: RawSession,
): GatewaySessions {
    if ((observers[workingDirectory] ?: 0) == 0 || workingDirectory in sessions) return this
    val initial = if (connectionError == null) raw else raw.withoutActivePrompt()
    return copy(sessions = sessions + (workingDirectory to initial))
}

private fun GatewaySessions.toSessionEvent(
    workingDirectory: String,
    openResult: Result<Unit, String>,
): PiSessionEvent? {
    val session = sessions[workingDirectory]?.toSnapshot()
    return when {
        connectionError != null -> PiSessionEvent.Disconnected(connectionError, session)
        session != null -> PiSessionEvent.Ready(session)
        openResult is Result.Failure -> PiSessionEvent.OpenFailed(openResult.error)
        else -> null
    }
}
