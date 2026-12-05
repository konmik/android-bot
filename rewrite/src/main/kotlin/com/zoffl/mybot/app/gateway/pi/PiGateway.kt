package com.zoffl.mybot.app.gateway.pi

import android.app.Application
import android.app.ForegroundServiceStartNotAllowedException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import com.zoffl.mybot.app.BuildConfig
import com.zoffl.mybot.app.util.AppDispatchers
import com.zoffl.mybot.app.util.Result
import com.zoffl.mybot.app.util.appJson
import com.zoffl.mybot.app.util.captureResult
import com.zoffl.mybot.app.util.flatMap
import com.zoffl.mybot.app.util.getOrElse
import com.zoffl.mybot.app.util.getOrNull
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

private val RPC_TIMEOUT = BuildConfig.PI_RPC_TIMEOUT_SECONDS.seconds
private const val BUFFER_CAPACITY = 256
private const val STOPPED_ERROR = "The Pi process stopped."
private const val CONNECT_FAILED_ERROR = "Could not connect to the Pi process."
private const val WRITE_FAILED_ERROR = "Could not write to Pi."
private const val BUFFER_OVERFLOW_ERROR = "The Pi process output buffer overflowed."
private const val RPC_REPLY_TIMEOUT_ERROR = "Pi did not reply in time."
private const val RPC_MISSING_PAYLOAD_ERROR = "Pi RPC reply did not contain a payload."
private const val RPC_INVALID_PAYLOAD_ERROR = "Invalid Pi RPC reply payload."
private const val DEFAULT_RPC_FAILURE_ERROR = "Pi RPC request failed."

sealed interface PiSessionEvent {
    data class Ready(val session: PiSessionState) : PiSessionEvent
    data class OpenFailed(val error: String) : PiSessionEvent
    data class Disconnected(val error: String, val session: PiSessionState? = null) : PiSessionEvent
}

data class PiSessionState(
    val messages: List<PiMessage> = emptyList(),
    val isBusy: Boolean = false,
    val prompt: PiPromptState? = null,
)

sealed interface PiPromptState {
    data object Running : PiPromptState
    data object Stopping : PiPromptState
    data class Finished(val error: String? = null) : PiPromptState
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

private data class RawSession(
    val sessionId: String,
    val messages: List<PiMessage>,
    val partial: PiMessage?,
    val isBusy: Boolean,
    val prompt: WirePrompt?,
)

private sealed interface RpcReplyEvent {
    data class Reply(val requestId: String, val line: String) : RpcReplyEvent
    data class Closed(val error: String) : RpcReplyEvent
}

private enum class ConnectionPhase { Connecting, Attached, Ready, Unavailable }

private data class GatewayState(
    val phase: ConnectionPhase = ConnectionPhase.Connecting,
    val connectionError: String? = null,
    val sessions: Map<String, RawSession> = emptyMap(),
    val observers: Map<String, Int> = emptyMap(),
    val openedDirectories: Set<String> = emptySet(),
    val closingDirectories: Set<String> = emptySet(),
)

class PiGateway(
    private val app: Application,
    private val dispatchers: AppDispatchers,
) {
    private val state = MutableStateFlow(GatewayState())
    private val replies = MutableSharedFlow<RpcReplyEvent>(extraBufferCapacity = BUFFER_CAPACITY)
    private val incomingLines = Channel<String>(BUFFER_CAPACITY)
    private val writeMutex = Mutex()
    private val serverMessenger = AtomicReference<Messenger?>(null)
    private val directoryLocks = ConcurrentHashMap<String, Mutex>()
    private val assembler = PiLineAssembler()
    private val clientMessenger = Messenger(
        Handler(Looper.getMainLooper()) { message ->
            handleServiceMessage(message)
            true
        },
    )
    private val scope = CoroutineScope(Job() + dispatchers.io)

    init {
        scope.launch { runConnection() }
        scope.launch { readIncomingLines() }
    }

    fun observeSession(workingDirectory: String): Flow<PiSessionEvent> = flow {
        waitUntilRegistered(workingDirectory)
        try {
            val openResult = withDirectoryLock(workingDirectory) { ensureDirectorySessionOpen(workingDirectory) }
            emitAll(state.mapNotNull { it.toSessionEvent(workingDirectory, openResult) }.distinctUntilChanged())
        } finally {
            withContext(NonCancellable) { unregisterAndScheduleClose(workingDirectory) }
        }
    }

    suspend fun startPrompt(workingDirectory: String, message: String): Result<Unit, String> {
        val command = WireCommand(UUID.randomUUID().toString(), WireCommandType.Prompt, workingDirectory, message = message)
        return sendAndAwaitReply(command).flatMap { decodeReply<Unit>(it) }
    }

    suspend fun cancelPrompt(workingDirectory: String): Result<Unit, String> {
        val activePromptId = state.value.sessions[workingDirectory]?.prompt.activePromptId()
            ?: return Result.Success(Unit)
        val command = WireCommand(UUID.randomUUID().toString(), WireCommandType.CancelPrompt, workingDirectory, promptId = activePromptId)
        return sendAndAwaitReply(command).flatMap { decodeReply<Unit>(it) }
    }

    private suspend fun waitUntilRegistered(workingDirectory: String) {
        while (true) {
            state.first { workingDirectory !in it.closingDirectories || it.connectionError != null }
            val registered = withDirectoryLock(workingDirectory) {
                if (workingDirectory in state.value.closingDirectories) {
                    false
                } else {
                    state.update { it.withObserver(workingDirectory) }
                    true
                }
            }
            if (registered) return
        }
    }

    private suspend fun ensureDirectorySessionOpen(workingDirectory: String): Result<Unit, String> {
        val current = state.value
        return when {
            current.connectionError != null -> Result.Failure(current.connectionError)
            workingDirectory in current.sessions -> Result.Success(Unit)
            else -> awaitReady().flatMap { openSession(workingDirectory) }
        }
    }

    private suspend fun openSession(workingDirectory: String): Result<Unit, String> {
        state.update { it.copy(openedDirectories = it.openedDirectories + workingDirectory) }
        val command = WireCommand(UUID.randomUUID().toString(), WireCommandType.GetState, workingDirectory)
        val raw = sendAndAwaitReply(command)
            .flatMap { decodeReply<WireSession>(it) }
            .getOrElse { return Result.Failure(it) }
            .toRaw()
        state.update { it.withInitialSession(workingDirectory, raw) }
        return Result.Success(Unit)
    }

    private fun unregisterAndScheduleClose(workingDirectory: String) {
        val previous = state.getAndUpdate { it.withoutObserver(workingDirectory) }
        if (previous.shouldScheduleClose(workingDirectory)) {
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                closeSessionInOwnerScope(workingDirectory)
            }
        }
    }

    private suspend fun closeSessionInOwnerScope(workingDirectory: String) {
        try {
            withDirectoryLock(workingDirectory) {
                val current = state.value
                if ((current.observers[workingDirectory] ?: 0) == 0 && current.connectionError == null) {
                    sendAndAwaitReply(WireCommand(UUID.randomUUID().toString(), WireCommandType.CloseSession, workingDirectory))
                }
            }
        } finally {
            state.update { it.copy(closingDirectories = it.closingDirectories - workingDirectory) }
        }
    }

    private suspend inline fun <T> withDirectoryLock(workingDirectory: String, action: () -> T): T =
        directoryLocks.computeIfAbsent(workingDirectory) { Mutex() }.withLock { action() }

    private suspend fun awaitReady(): Result<Unit, String> = state.mapNotNull { current ->
        when (current.phase) {
            ConnectionPhase.Ready -> Result.Success(Unit)
            ConnectionPhase.Unavailable -> Result.Failure(current.connectionError ?: STOPPED_ERROR)
            ConnectionPhase.Connecting, ConnectionPhase.Attached -> null
        }
    }.first()

    private suspend fun sendAndAwaitReply(command: WireCommand): Result<String, String> {
        awaitReady().getOrElse { return Result.Failure(it) }
        return withTimeoutOrNull(RPC_TIMEOUT) {
            replies
                .onSubscription {
                    val error = state.value.connectionError
                    if (error != null) {
                        emit(RpcReplyEvent.Closed(error))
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
        return withContext(dispatchers.io) {
            writeMutex.withLock {
                val remote = serverMessenger.get()
                if (remote == null || state.value.phase == ConnectionPhase.Unavailable) {
                    return@withLock Result.Failure(WRITE_FAILED_ERROR)
                }
                if (sendLine(remote, encoded) is Result.Failure) {
                    markUnavailable(WRITE_FAILED_ERROR)
                    Result.Failure(WRITE_FAILED_ERROR)
                } else {
                    Result.Success(Unit)
                }
            }
        }
    }

    private suspend fun runConnection() {
        val intent = Intent(app, PiProcessService::class.java)
        val started = startForegroundServiceSafely(intent)
        if (started is Result.Failure) {
            markUnavailable(started.error)
            return
        }
        bindAndMonitor(intent)
    }

    private fun startForegroundServiceSafely(intent: Intent): Result<Unit, String> =
        captureResult("Could not start the Pi process.") {
            try {
                app.startForegroundService(intent)
            } catch (_: ForegroundServiceStartNotAllowedException) {
            }
        }

    private suspend fun bindAndMonitor(intent: Intent) {
        val connected = Channel<Messenger>(Channel.CONFLATED)
        val disconnected = Channel<String>(Channel.CONFLATED)
        val serviceConnection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                if (service == null) disconnected.trySend(CONNECT_FAILED_ERROR)
                else connected.trySend(Messenger(service))
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                disconnected.trySend(STOPPED_ERROR)
            }

            override fun onBindingDied(name: ComponentName?) {
                disconnected.trySend(STOPPED_ERROR)
            }
        }
        val bound = captureResult("Could not bind to the Pi process.") {
            app.bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
        }.getOrElse {
            markUnavailable(it)
            return
        }
        if (!bound) {
            markUnavailable(CONNECT_FAILED_ERROR)
            return
        }
        try {
            monitorBoundConnection(connected, disconnected)
        } finally {
            captureResult("Could not unbind from the Pi process.") { app.unbindService(serviceConnection) }
        }
    }

    private suspend fun monitorBoundConnection(connected: Channel<Messenger>, disconnected: Channel<String>) {
        val remote = select {
            disconnected.onReceive { Result.Failure(it) }
            connected.onReceive { Result.Success(it) }
        }.getOrElse {
            markUnavailable(it)
            return
        }
        val attached = attachToRemote(remote)
        if (attached is Result.Failure) {
            markUnavailable(attached.error)
            return
        }
        markUnavailable(disconnected.receive())
    }

    private suspend fun attachToRemote(remote: Messenger): Result<Unit, String> = writeMutex.withLock {
        val sent = sendAttach(remote, clientMessenger)
        if (sent is Result.Failure) return@withLock sent
        serverMessenger.set(remote)
        state.update { if (it.phase == ConnectionPhase.Connecting) it.copy(phase = ConnectionPhase.Attached) else it }
        Result.Success(Unit)
    }

    private suspend fun readIncomingLines() {
        for (line in incomingLines) {
            handleWireLine(line)
        }
    }

    private suspend fun handleWireLine(line: String) {
        val header = decodeJson<WireHeader>(line).getOrNull() ?: return
        when (header.type) {
            WireMessageType.Ready -> Unit
            WireMessageType.Response -> header.id?.let { replies.emit(RpcReplyEvent.Reply(it, line)) }
            WireMessageType.Session -> applySessionUpdate(line)
            WireMessageType.Message -> applyStreamingMessage(line)
        }
    }

    private fun applySessionUpdate(line: String) {
        val update = decodeJson<WireSessionUpdate>(line).getOrNull() ?: return
        state.update { it.withSessionUpdate(update) }
    }

    private fun applyStreamingMessage(line: String) {
        val update = decodeJson<WireMessageUpdate>(line).getOrNull() ?: return
        state.update { it.withStreamingMessage(update) }
    }

    private fun handleServiceMessage(message: Message) {
        when (message.what) {
            IPC_MSG_READY -> markReady()
            IPC_MSG_UNAVAILABLE -> markUnavailable(message.data.getString(IPC_KEY_ERROR) ?: STOPPED_ERROR)
            IPC_MSG_LINE -> enqueueIncomingLine(message)
        }
    }

    private fun markReady() {
        state.update { if (it.phase != ConnectionPhase.Unavailable) it.copy(phase = ConnectionPhase.Ready) else it }
    }

    private fun enqueueIncomingLine(message: Message) {
        val line = assembler.appendChunk(message) ?: return
        val sent = incomingLines.trySend(line)
        if (sent.isFailure && !sent.isClosed) markUnavailable(BUFFER_OVERFLOW_ERROR)
    }

    private fun markUnavailable(error: String) {
        state.update { current ->
            if (current.phase == ConnectionPhase.Unavailable) current
            else current.copy(
                phase = ConnectionPhase.Unavailable,
                connectionError = error,
                closingDirectories = emptySet(),
                sessions = current.sessions.mapValues { (_, session) -> session.withoutActivePrompt() },
            )
        }
        serverMessenger.set(null)
        incomingLines.close()
        replies.tryEmit(RpcReplyEvent.Closed(error))
        scope.cancel()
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

private fun WireSession.toRaw(): RawSession = RawSession(
    sessionId = sessionId,
    messages = messages.map { it.toDomain() },
    partial = partial?.toDomain(),
    isBusy = busy,
    prompt = prompt,
)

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

private fun WirePrompt?.activePromptId(): String? = when (this) {
    is WirePrompt.Running -> id
    is WirePrompt.Stopping -> id
    else -> null
}

private fun WirePrompt.toPublic(): PiPromptState = when (this) {
    is WirePrompt.Running -> PiPromptState.Running
    is WirePrompt.Stopping -> PiPromptState.Stopping
    is WirePrompt.Finished -> PiPromptState.Finished(error)
}

private fun RawSession.toPublicState(): PiSessionState = PiSessionState(
    messages = if (partial != null) messages + partial else messages,
    isBusy = isBusy,
    prompt = prompt?.toPublic(),
)

private fun RawSession.withoutActivePrompt(): RawSession =
    copy(isBusy = false, prompt = prompt as? WirePrompt.Finished)

private fun GatewayState.withObserver(workingDirectory: String): GatewayState =
    copy(observers = observers + (workingDirectory to ((observers[workingDirectory] ?: 0) + 1)))

private fun GatewayState.withoutObserver(workingDirectory: String): GatewayState {
    val count = observers[workingDirectory] ?: 0
    if (count > 1) return copy(observers = observers + (workingDirectory to (count - 1)))
    val closing = if (shouldScheduleClose(workingDirectory)) closingDirectories + workingDirectory else closingDirectories
    return copy(
        observers = observers - workingDirectory,
        sessions = sessions - workingDirectory,
        openedDirectories = openedDirectories - workingDirectory,
        closingDirectories = closing,
    )
}

private fun GatewayState.hasHostSession(workingDirectory: String): Boolean =
    workingDirectory in openedDirectories || workingDirectory in sessions

private fun GatewayState.shouldScheduleClose(workingDirectory: String): Boolean =
    observers[workingDirectory] == 1 && hasHostSession(workingDirectory) && connectionError == null

private fun GatewayState.withSessionUpdate(update: WireSessionUpdate): GatewayState =
    if (observers[update.cwd] == null || update.cwd in closingDirectories) this
    else copy(sessions = sessions + (update.cwd to update.data.toRaw()))

private fun GatewayState.withStreamingMessage(update: WireMessageUpdate): GatewayState {
    val session = sessions[update.cwd] ?: return this
    if (update.sessionId != session.sessionId || !session.isBusy) return this
    return copy(sessions = sessions + (update.cwd to session.copy(partial = update.message.toDomain())))
}

private fun GatewayState.withInitialSession(workingDirectory: String, raw: RawSession): GatewayState {
    if (observers[workingDirectory] == null || workingDirectory in sessions) return this
    return copy(sessions = sessions + (workingDirectory to raw))
}

private fun GatewayState.toSessionEvent(workingDirectory: String, openResult: Result<Unit, String>): PiSessionEvent? {
    val session = sessions[workingDirectory]?.toPublicState()
    return when {
        connectionError != null -> PiSessionEvent.Disconnected(connectionError, session)
        session != null -> PiSessionEvent.Ready(session)
        openResult is Result.Failure -> PiSessionEvent.OpenFailed(openResult.error)
        else -> null
    }
}
