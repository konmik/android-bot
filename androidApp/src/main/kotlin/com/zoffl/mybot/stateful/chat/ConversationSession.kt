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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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

    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val connectionLock = Any()
    private val deviceOwner = deviceControl.register(origin.displayPolicy)
    private val mutableState = MutableStateFlow(ChatState())
    val state = mutableState.asStateFlow()
    private val commandIds = AtomicLong()
    private val writerMutex = Mutex()
    private var connection: AgentConnection? = null
    private var writer: BufferedWriter? = null
    private val startup = CompletableDeferred<Result<Unit, String>>()
    private val stderr = AtomicReference("")
    private var promptTurn: PromptTurn? = null
    private var steeringRequest: SteeringRequest? = null
    @Volatile private var closed = false

    init {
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
                                synchronized(connectionLock) {
                                    val wasResponding = mutableState.value.phase == ChatPhase.Responding
                                    val turn = promptTurn
                                    val initialized = !startup.isCompleted && event.type == "response" && event.command == "get_messages" && event.success
                                    if (initialized) startup.complete(Result.Success(Unit))
                                    val current = mutableState.value
                                    val received = turn?.receive(current, event) ?: current.receive(event)
                                    val steering = steeringRequest?.takeIf { event.type == "response" && event.command == "steer" && event.id == it.id }
                                    if (steering != null) steeringRequest = null
                                    val next = if (steering != null && !event.success) received.copy(rejectedPrompt = steering.prompt) else received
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
                command(SessionCommand(nextId(), "get_state")).getOrElse { fail(it); return@launch }
                command(SessionCommand(nextId(), "get_messages")).getOrElse { fail(it); return@launch }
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
            if (closed || (prompt.isBlank() && images.isEmpty()) || !startup.isCompleted || mutableState.value.phase != ChatPhase.Ready || mutableState.value.agentBusy) return false
            id = nextId()
            val turn = PromptTurn(id, mutableState.value, ChatPrompt(prompt, images.toList()))
            promptTurn = turn
            deviceControl.resume(deviceOwner, origin.displayPolicy)
            mutableState.update { turn.start(it) }
        }
        scope.launch {
            command(promptCommand(id, prompt, images)).getOrElse { if (!closed) fail(it) }
        }
        return true
    }

    private fun nextId() = "android-${commandIds.incrementAndGet()}"

    fun steer(prompt: String, images: List<ChatImage> = emptyList()): Boolean {
        val request: SteeringRequest
        synchronized(connectionLock) {
            val current = mutableState.value
            if (closed || (prompt.isBlank() && images.isEmpty()) || !startup.isCompleted ||
                current.phase != ChatPhase.Responding || !current.agentBusy || steeringRequest != null) return false
            request = SteeringRequest(nextId(), ChatPrompt(prompt, images.toList()))
            steeringRequest = request
            mutableState.update { it.copy(error = null, rejectedPrompt = null) }
        }
        scope.launch {
            command(steerCommand(request.id, request.prompt.text, request.prompt.images)).getOrElse { if (!closed) fail(it) }
        }
        return true
    }

    fun loadOlder() {
        val cursor = synchronized(connectionLock) {
            val current = mutableState.value
            if (closed || current.loadingHistory || !current.hasOlderMessages ||
                current.phase == ChatPhase.Starting || current.phase == ChatPhase.Failed) return
            val before = current.historyCursor ?: return
            mutableState.update { it.copy(loadingHistory = true, historyError = null) }
            before
        }
        scope.launch {
            command(SessionCommand(nextId(), "load_history", before = cursor)).getOrElse { message ->
                if (!closed) mutableState.update { it.copy(loadingHistory = false, historyError = message) }
            }
        }
    }

    private suspend fun command(command: SessionCommand): Result<Unit, String> = writerMutex.withLock {
        val output = writer ?: return@withLock Result.Failure("The session is not running.")
        captureResult({ it.message ?: "Could not write to the session." }) {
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
            mutableState.update {
                val failed = if (it.phase == ChatPhase.Failed) it else (promptTurn?.failure(it) ?: it).copy(
                    phase = ChatPhase.Failed, agentBusy = false, error = message, activity = PiActivity.Idle)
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
