package com.zoffl.mybot.stateful.chat

import java.io.BufferedReader
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import com.zoffl.mybot.gateway.runtime.promptCommand
import com.zoffl.mybot.gateway.runtime.steerCommand
import com.zoffl.mybot.gateway.runtime.receive
import com.zoffl.mybot.gateway.runtime.AgentConnection
import com.zoffl.mybot.gateway.runtime.SessionCommand
import com.zoffl.mybot.gateway.runtime.decodeSessionEvent
import com.zoffl.mybot.stateful.chat.PromptTurn
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.stateful.readiness.Readiness
import java.io.BufferedWriter
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import com.zoffl.mybot.gateway.runtime.AgentRuntimeReservations
import kotlinx.coroutines.cancel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlin.time.Duration.Companion.seconds
import java.io.InputStream
import java.io.IOException

typealias ConversationEventReader = suspend (InputStream, suspend (String) -> Boolean) -> Boolean

class ConversationSession(
    private val origin: ConversationOrigin = ConversationOrigin.OpenChat,
    private val deviceControl: AndroidDeviceControl,
    private val reservations: AgentRuntimeReservations,
    ioDispatcher: CoroutineDispatcher,
    private val readEvents: ConversationEventReader = ::readConversationEvents,
    private val openConnection: suspend (String) -> Result<AgentConnection, String>,
) {
    private data class SteeringRequest(val id: String, val prompt: ChatPrompt)
    private data class ControlRequest(val id: String, val action: ChatControl, val completion: CompletableDeferred<Boolean>)
    private data class CommandWrite(val command: SessionCommand, val completion: CompletableDeferred<Result<Unit, String>>? = null)

    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val connectionLock = Any()
    private val deviceOwner = deviceControl.register(origin.displayPolicy)
    private val mutableState = MutableStateFlow(ChatState())
    val state = mutableState.asStateFlow()
    private val commandIds = AtomicLong()
    private val commands = Channel<CommandWrite>(Channel.UNLIMITED)
    private var connection: AgentConnection? = null
    private var writer: BufferedWriter? = null
    private val startup = CompletableDeferred<Result<Unit, String>>()
    private val stderr = AtomicReference("")
    private var promptTurn: PromptTurn? = null
    private var steeringRequest: SteeringRequest? = null
    private var controlRequest: ControlRequest? = null
    @Volatile private var closed = false

    init {
        scope.launch {
            for (queued in commands) {
                val written = command(queued.command)
                queued.completion?.complete(written)
                if (written is Result.Failure) {
                    if (queued.command.type == "load_history") {
                        if (!closed) mutableState.update { it.copy(loadingHistory = false, historyError = written.error) }
                    } else {
                        if (!closed) fail(written.error)
                        break
                    }
                }
            }
        }
        deviceControl.state
            .map { device ->
                when (device) {
                    is Readiness.Ready -> false
                    is Readiness.Partial -> deviceOwner in device.state.accessRequiredOwners
                    Readiness.Loading, Readiness.NotSetUp -> false
                }
            }
            .distinctUntilChanged()
            .onEach { requiresAccess ->
                mutableState.update { it.copy(requiresDeviceControlAccess = requiresAccess) }
            }
            .launchIn(scope)
        scope.launch {
            var started = false
            var acquired: AgentConnection? = null
            try {
                val opened = withContext(NonCancellable) {
                    openConnection(deviceOwner).also { if (it is Result.Success) acquired = it.value }
                }.getOrElse { fail(it); return@launch }
                val installed = synchronized(connectionLock) {
                    if (closed) false
                    else {
                        connection = opened
                        writer = BufferedWriter(opened.output.writer())
                        true
                    }
                }
                if (!installed) {
                    opened.close()
                    return@launch
                }
                writeStartupCommand(SessionCommand(nextId(), "get_state")).getOrElse { fail(it); return@launch }
                writeStartupCommand(SessionCommand(nextId(), "get_messages")).getOrElse { fail(it); return@launch }
                opened.errors?.let { errors ->
                    scope.launch {
                        try {
                            BufferedReader(errors.reader()).use { reader ->
                                reader.lineSequence().forEach { line ->
                                    stderr.updateAndGet { (it + line + '\n').takeLast(4096) }
                                }
                            }
                        } catch (error: IOException) {
                            if (!closed) fail(error.message ?: "Could not read from the session.")
                        }
                    }
                }
                scope.launch {
                    try {
                        val ended = readEvents(opened.input) { line ->
                            if (line.isNotBlank()) {
                                val event = decodeSessionEvent(line).getOrElse { fail(it); return@readEvents false }
                                var released: Job? = null
                                var completedControl: ControlRequest? = null
                                synchronized(connectionLock) {
                                    val wasResponding = mutableState.value.phase == ChatPhase.Responding
                                    val control = controlRequest?.takeIf {
                                        event.type == "response" && event.id == it.id && event.command == it.action.command
                                    }
                                    if (event.type == "response" && event.command in setOf("abort", "clear") && control == null) return@synchronized
                                    if (control != null) {
                                        completedControl = control
                                        controlRequest = null
                                        if (event.success) {
                                            promptTurn = null
                                            steeringRequest = null
                                        }
                                    }
                                    val turn = promptTurn
                                    val initialized = !startup.isCompleted && event.type == "response" && event.command == "get_messages" && event.success
                                    if (initialized) startup.complete(Result.Success(Unit))
                                    val current = mutableState.value
                                    val received = turn?.receive(current, event) ?: current.receive(event)
                                    val steering = steeringRequest?.takeIf { event.type == "response" && event.command == "steer" && event.id == it.id }
                                    if (steering != null) steeringRequest = null
                                    val steered = if (steering != null && !event.success) received.copy(rejectedPrompt = steering.prompt) else received
                                    val next = if (control != null) steered.copy(pendingControl = null,
                                        rejectedPrompt = if (event.success && control.action == ChatControl.Clear) null else steered.rejectedPrompt) else steered
                                    val result = when {
                                        initialized -> next.copy(phase = if (event.data?.isStreaming == true || event.data?.isBusy == true) ChatPhase.Responding else ChatPhase.Ready)
                                        !startup.isCompleted -> next.copy(phase = ChatPhase.Starting)
                                        else -> next
                                    }
                                    val published = if (wasResponding && result.phase == ChatPhase.Ready) {
                                        released = deviceControl.finish(deviceOwner)
                                        result.copy(phase = ChatPhase.Responding)
                                    } else result
                                    mutableState.update { published.copy(requiresDeviceControlAccess = it.requiresDeviceControlAccess) }
                                    if (turn?.state?.value?.complete == true) promptTurn = null
                                }
                                released?.let { cleanup ->
                                    cleanup.join()
                                    synchronized(connectionLock) {
                                        if (!closed && mutableState.value.phase == ChatPhase.Responding) {
                                            mutableState.update { it.copy(phase = ChatPhase.Ready) }
                                        }
                                    }
                                }
                                completedControl?.completion?.complete(event.success)
                                if (event.type == "fatal") fail(event.error ?: "The agent session stopped.")
                                if (event.type == "response" && !event.success && !startup.isCompleted) {
                                    fail(event.error ?: "Could not connect to the session.")
                                }
                            }
                            true
                        }
                        if (ended && !closed) fail("The session stopped. " + stderr.get().trim())
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        if (!closed) fail(error.message ?: "Could not read from the session.")
                    }
                }
                val ready = withTimeoutOrNull(60.seconds) { startup.await() } ?: Result.Failure("Could not start the session.")
                ready.getOrElse { fail(it); return@launch }
                started = true
            } catch (cancelled: CancellationException) {
                startup.cancel(cancelled)
                if (!closed) fail(cancelled.message ?: "Could not start the session.")
                throw cancelled
            } catch (error: Exception) {
                if (!closed) fail(error.message ?: "Could not start the session.")
            } finally {
                finishStartup(started, acquired)
            }
        }
    }

    private fun finishStartup(started: Boolean, acquired: AgentConnection?) {
        if (!started) {
            startup.cancel()
            releaseDeviceOwner()
            captureResult({ it.message ?: "Could not close the session." }) { acquired?.close(); Unit }.getOrElse { }
        }
    }

    fun send(prompt: String, images: List<ChatImage> = emptyList(), origin: ConversationOrigin = this.origin): Boolean {
        val id: String
        synchronized(connectionLock) {
            if (closed || (prompt.isBlank() && images.isEmpty()) || !startup.isCompleted || controlRequest != null || mutableState.value.phase != ChatPhase.Ready || mutableState.value.agentBusy) return false
            id = nextId()
            val turn = PromptTurn(id, mutableState.value, ChatPrompt(prompt, images.toList()))
            if (!commands.trySend(CommandWrite(promptCommand(id, prompt, images))).isSuccess) return false
            promptTurn = turn
            deviceControl.resume(deviceOwner, origin.displayPolicy)
            mutableState.update { turn.start(it) }
        }
        return true
    }

    private fun nextId() = "android-${commandIds.incrementAndGet()}"

    fun steer(prompt: String, images: List<ChatImage> = emptyList()): Boolean {
        val request: SteeringRequest
        synchronized(connectionLock) {
            val current = mutableState.value
            if (closed || (prompt.isBlank() && images.isEmpty()) || !startup.isCompleted ||
                current.phase != ChatPhase.Responding || !current.agentBusy || steeringRequest != null || controlRequest != null) return false
            request = SteeringRequest(nextId(), ChatPrompt(prompt, images.toList()))
            if (!commands.trySend(CommandWrite(steerCommand(request.id, request.prompt.text, request.prompt.images))).isSuccess) return false
            steeringRequest = request
            mutableState.update { it.copy(error = null, rejectedPrompt = null) }
        }
        return true
    }

    suspend fun control(action: ChatControl): Boolean {
        val request = synchronized(connectionLock) {
            val current = mutableState.value
            val allowed = when (action) {
                ChatControl.Stop -> current.phase == ChatPhase.Responding
                ChatControl.Clear -> current.phase == ChatPhase.Ready && !current.agentBusy && !current.loadingHistory
            }
            if (closed || !startup.isCompleted || controlRequest != null || !allowed) return false
            val queued = ControlRequest(nextId(), action, CompletableDeferred())
            if (!commands.trySend(CommandWrite(SessionCommand(queued.id, action.command))).isSuccess) return false
            controlRequest = queued
            mutableState.update { state -> state.copy(pendingControl = action, error = null) }
            queued
        }
        scope.launch {
            if (withTimeoutOrNull(60.seconds) { request.completion.await() } == null && !closed) {
                fail("The chat control request timed out.")
            }
        }
        return request.completion.await()
    }

    fun loadOlder() {
        synchronized(connectionLock) {
            val current = mutableState.value
            if (closed || current.loadingHistory || !current.hasOlderMessages ||
                current.phase == ChatPhase.Starting || current.phase == ChatPhase.Failed || current.pendingControl != null) return
            val before = current.historyCursor ?: return
            if (!commands.trySend(CommandWrite(SessionCommand(nextId(), "load_history", before = before))).isSuccess) return
            mutableState.update { it.copy(loadingHistory = true, historyError = null) }
        }
    }

    private suspend fun writeStartupCommand(command: SessionCommand): Result<Unit, String> {
        val completion = CompletableDeferred<Result<Unit, String>>()
        commands.send(CommandWrite(command, completion))
        return completion.await()
    }

    private fun command(command: SessionCommand): Result<Unit, String> {
        val output = writer ?: return Result.Failure("The session is not running.")
        return captureResult({ it.message ?: "Could not write to the session." }) {
            output.write(appJson.encodeToString(command))
            output.newLine()
            output.flush()
        }
    }

    private fun releaseDeviceOwner() {
        deviceControl.unregister(deviceOwner)
    }

    private fun fail(message: String) {
        releaseDeviceOwner()
        synchronized(connectionLock) {
            val steering = steeringRequest
            steeringRequest = null
            controlRequest?.completion?.complete(false)
            controlRequest = null
            mutableState.update {
                val failed = if (it.phase == ChatPhase.Failed) it else (promptTurn?.failure(it) ?: it).copy(
                    phase = ChatPhase.Failed, agentBusy = false, pendingControl = null, error = message, activity = PiActivity.Idle)
                if (steering == null) failed else failed.copy(rejectedPrompt = steering.prompt)
            }
        }
        startup.complete(Result.Failure(message))
        val stopped = synchronized(connectionLock) { connection.also { connection = null; writer = null } }
        captureResult({ it.message ?: "Could not close the session." }) { stopped?.close(); Unit }.getOrElse { }
    }

    suspend fun awaitClosed(sessionId: String): Result<Unit, String> = withContext(NonCancellable) {
        scope.coroutineContext[Job]!!.join()
        reservations.awaitAvailable(sessionId)
    }

    fun close() {
        val stopped = synchronized(connectionLock) {
            if (closed) return
            closed = true
            steeringRequest?.let { request -> mutableState.update { it.copy(rejectedPrompt = request.prompt) } }
            steeringRequest = null
            controlRequest?.completion?.complete(false)
            controlRequest = null
            mutableState.update { it.copy(pendingControl = null) }
            commands.close()
            connection.also { connection = null; writer = null }
        }
        releaseDeviceOwner()
        stopped?.close()
        scope.cancel()
    }
}



suspend fun readConversationEvents(input: InputStream, receive: suspend (String) -> Boolean): Boolean {
    BufferedReader(input.reader()).use { reader ->
        while (true) {
            val line = reader.readLine() ?: return true
            if (!receive(line)) return false
        }
    }
}
