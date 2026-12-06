package com.zoffl.mybot.app.gateway.pi

import com.zoffl.mybot.app.BuildConfig
import com.zoffl.mybot.app.util.AppDispatchers
import com.zoffl.mybot.app.util.Result
import com.zoffl.mybot.app.util.appJson
import com.zoffl.mybot.app.util.captureResult
import com.zoffl.mybot.app.util.flatMap
import com.zoffl.mybot.app.util.getOrElse
import com.zoffl.mybot.app.util.getOrNull
import java.util.UUID
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

private val RPC_TIMEOUT = BuildConfig.PI_RPC_TIMEOUT_SECONDS.seconds
private const val STREAM_BUFFER_CAPACITY = 256
private const val WRITE_FAILED_ERROR = "Could not write to Pi."
private const val RPC_REPLY_TIMEOUT_ERROR = "Pi did not reply in time."
private const val RPC_MISSING_PAYLOAD_ERROR = "Pi RPC reply did not contain a payload."
private const val RPC_INVALID_PAYLOAD_ERROR = "Invalid Pi RPC reply payload."
private const val DEFAULT_RPC_FAILURE_ERROR = "Pi RPC request failed."

sealed interface PiRawPrompt {
    data class Running(val id: String) : PiRawPrompt
    data class Stopping(val id: String) : PiRawPrompt
    data class Finished(val id: String, val error: String? = null) : PiRawPrompt
}

data class PiRawSession(
    val sessionId: String,
    val messages: List<PiMessage>,
    val partial: PiMessage?,
    val isBusy: Boolean,
    val prompt: PiRawPrompt?,
)

sealed interface PiHostUpdate {
    data class Session(val workingDirectory: String, val session: PiRawSession) : PiHostUpdate
    data class StreamingMessage(val workingDirectory: String, val sessionId: String, val message: PiMessage) : PiHostUpdate
}

@Serializable
private enum class WireCommandType {
    @SerialName("get_state") GetState,
    @SerialName("prompt") Prompt,
    @SerialName("cancel_prompt") CancelPrompt,
    @SerialName("close_session") CloseSession,
}

@Serializable
private data class WireCommand(
    val id: String,
    val type: WireCommandType,
    val cwd: String,
    val message: String? = null,
    val promptId: String? = null,
)

@Serializable
private enum class WireMessageType {
    @SerialName("ready") Ready,
    @SerialName("response") Response,
    @SerialName("session") Session,
    @SerialName("message") Message,
}

@Serializable
private data class WireHeader(val type: WireMessageType, val id: String? = null)

@Serializable
private data class WireFrame<out T>(
    val success: Boolean = false,
    val error: String? = null,
    val data: T? = null,
)

@Serializable
private sealed interface WirePrompt {
    @Serializable @SerialName("running") data class Running(val id: String) : WirePrompt
    @Serializable @SerialName("stopping") data class Stopping(val id: String) : WirePrompt
    @Serializable @SerialName("finished") data class Finished(val id: String, val error: String? = null) : WirePrompt
}

@Serializable
private data class WireContent(val type: String, val text: String? = null, val name: String? = null)

@Serializable
private data class WireMessage(
    val role: String,
    val content: List<WireContent>,
    val errorMessage: String? = null,
    val toolName: String? = null,
)

@Serializable
private data class WireSession(
    val sessionId: String,
    val messages: List<WireMessage> = emptyList(),
    val partial: WireMessage? = null,
    val busy: Boolean = false,
    val prompt: WirePrompt? = null,
)

@Serializable
private data class WireSessionUpdate(val cwd: String, val data: WireSession)

@Serializable
private data class WireMessageUpdate(val cwd: String, val sessionId: String, val message: WireMessage)

private sealed interface RpcReplyEvent {
    data class Reply(val requestId: String, val line: String) : RpcReplyEvent
    data class Closed(val error: String) : RpcReplyEvent
}

class PiCommandClient(
    private val connection: PiServiceConnection,
    dispatchers: AppDispatchers,
) {
    private val replies = MutableSharedFlow<RpcReplyEvent>(extraBufferCapacity = STREAM_BUFFER_CAPACITY)
    private val updateEvents = MutableSharedFlow<PiHostUpdate>(extraBufferCapacity = STREAM_BUFFER_CAPACITY)
    private val scope = CoroutineScope(Job() + dispatchers.io)

    val connectionStatus: StateFlow<PiConnectionStatus> = connection.status
    val updates: Flow<PiHostUpdate> = updateEvents

    init {
        scope.launch { readIncomingLines() }
        scope.launch { observeDisconnection() }
    }

    suspend fun awaitReady(): Result<Unit, String> = connection.awaitReady()

    suspend fun getState(workingDirectory: String): Result<PiRawSession, String> {
        val command = WireCommand(UUID.randomUUID().toString(), WireCommandType.GetState, workingDirectory)
        return sendAndAwaitReply(command)
            .flatMap { decodeReply<WireSession>(it) }
            .flatMap { Result.Success(it.toRaw()) }
    }

    suspend fun startPrompt(workingDirectory: String, message: String): Result<Unit, String> {
        val command = WireCommand(UUID.randomUUID().toString(), WireCommandType.Prompt, workingDirectory, message = message)
        return sendAndAwaitReply(command).flatMap { decodeReply<Unit>(it) }
    }

    suspend fun cancelPrompt(workingDirectory: String, promptId: String): Result<Unit, String> {
        val command = WireCommand(UUID.randomUUID().toString(), WireCommandType.CancelPrompt, workingDirectory, promptId = promptId)
        return sendAndAwaitReply(command).flatMap { decodeReply<Unit>(it) }
    }

    suspend fun closeSession(workingDirectory: String): Result<Unit, String> {
        val command = WireCommand(UUID.randomUUID().toString(), WireCommandType.CloseSession, workingDirectory)
        return sendAndAwaitReply(command).flatMap { Result.Success(Unit) }
    }

    private suspend fun sendAndAwaitReply(command: WireCommand): Result<String, String> {
        connection.awaitReady().getOrElse { return Result.Failure(it) }
        return withTimeoutOrNull(RPC_TIMEOUT) {
            replies
                .onSubscription {
                    val status = connection.status.value
                    if (status is PiConnectionStatus.Unavailable) {
                        emit(RpcReplyEvent.Closed(status.error))
                    } else {
                        val sent = sendCommand(command)
                        if (sent is Result.Failure) emit(RpcReplyEvent.Closed(sent.error))
                    }
                }
                .mapNotNull { matchReplyEvent(it, command.id) }
                .first()
        } ?: Result.Failure(RPC_REPLY_TIMEOUT_ERROR)
    }

    private fun matchReplyEvent(event: RpcReplyEvent, requestId: String): Result<String, String>? = when (event) {
        is RpcReplyEvent.Reply -> event.takeIf { it.requestId == requestId }?.let { Result.Success(it.line) }
        is RpcReplyEvent.Closed -> Result.Failure(event.error)
    }

    private suspend fun sendCommand(command: WireCommand): Result<Unit, String> {
        val encoded = captureResult(WRITE_FAILED_ERROR) { appJson.encodeToString(command) }
            .getOrElse { return Result.Failure(it) }
        return connection.sendRawLine(encoded)
    }

    private suspend fun readIncomingLines() {
        connection.incomingLines.collect { line -> handleWireLine(line) }
    }

    private suspend fun observeDisconnection() {
        val unavailable = connection.status.filterIsInstance<PiConnectionStatus.Unavailable>().first()
        replies.tryEmit(RpcReplyEvent.Closed(unavailable.error))
        scope.cancel()
    }

    private suspend fun handleWireLine(line: String) {
        val header = decodeJson<WireHeader>(line).getOrNull() ?: return
        when (header.type) {
            WireMessageType.Ready -> Unit
            WireMessageType.Response -> header.id?.let { replies.emit(RpcReplyEvent.Reply(it, line)) }
            WireMessageType.Session -> forwardSessionUpdate(line)
            WireMessageType.Message -> forwardStreamingMessage(line)
        }
    }

    private suspend fun forwardSessionUpdate(line: String) {
        val update = decodeJson<WireSessionUpdate>(line).getOrNull() ?: return
        updateEvents.emit(PiHostUpdate.Session(update.cwd, update.data.toRaw()))
    }

    private suspend fun forwardStreamingMessage(line: String) {
        val update = decodeJson<WireMessageUpdate>(line).getOrNull() ?: return
        updateEvents.emit(PiHostUpdate.StreamingMessage(update.cwd, update.sessionId, update.message.toDomain()))
    }

    private inline fun <reified T> decodeReply(line: String): Result<T, String> =
        decodeJson<WireFrame<T>>(line).flatMap { frame ->
            when {
                !frame.success -> Result.Failure(frame.error ?: DEFAULT_RPC_FAILURE_ERROR)
                frame.data != null -> Result.Success(frame.data)
                else -> Result.Failure(RPC_MISSING_PAYLOAD_ERROR)
            }
        }

    private inline fun <reified T> decodeJson(line: String): Result<T, String> =
        captureResult(RPC_INVALID_PAYLOAD_ERROR) { appJson.decodeFromString<T>(line) }
}

private fun WireSession.toRaw(): PiRawSession = PiRawSession(
    sessionId = sessionId,
    messages = messages.map { it.toDomain() },
    partial = partial?.toDomain(),
    isBusy = busy,
    prompt = prompt?.toRaw(),
)

private fun WirePrompt.toRaw(): PiRawPrompt = when (this) {
    is WirePrompt.Running -> PiRawPrompt.Running(id)
    is WirePrompt.Stopping -> PiRawPrompt.Stopping(id)
    is WirePrompt.Finished -> PiRawPrompt.Finished(id, error)
}

private fun WireMessage.toDomain(): PiMessage = PiMessage(
    role = toRole(),
    parts = content.mapNotNull { it.toDomain() },
    errorMessage = errorMessage?.takeUnless { it.isBlank() },
)

private fun WireContent.toDomain(): PiMessagePart? = when (type) {
    "text" -> nonBlankTextPart(text)
    "toolCall" -> name?.let(PiMessagePart::ToolCall)
    "image" -> PiMessagePart.Image
    else -> null
}

private fun nonBlankTextPart(text: String?): PiMessagePart.Text? =
    text?.takeUnless { it.isBlank() }?.let(PiMessagePart::Text)

private fun WireMessage.toRole(): PiMessageRole = when (role) {
    "user" -> PiMessageRole.User
    "assistant" -> PiMessageRole.Assistant
    "system" -> PiMessageRole.System
    "toolResult" -> PiMessageRole.ToolResult(toolName)
    else -> PiMessageRole.Other
}
