package com.zoffl.mybot.chat

import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.captureResult
import com.zoffl.mybot.result.getOrElse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import com.zoffl.mybot.runtime.promptCommand
import com.zoffl.mybot.runtime.receive
import com.zoffl.mybot.runtime.AgentConnection
import com.zoffl.mybot.runtime.SessionCommand
import com.zoffl.mybot.runtime.decodeSessionEvent
import com.zoffl.mybot.runtime.PromptTurn
import com.zoffl.mybot.serialization.appJson
import com.zoffl.mybot.device.DeviceControl
import com.zoffl.mybot.readiness.Readiness
import java.io.BufferedWriter
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import com.zoffl.mybot.runtime.AgentRuntimeReservations
import kotlinx.coroutines.cancel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.Duration.Companion.seconds
import java.util.concurrent.ConcurrentHashMap
import java.io.IOException
import com.zoffl.mybot.settings.ModelRef

class ConversationSession constructor(
    private val origin: ConversationOrigin = ConversationOrigin.OpenChat,
    private val deviceControl: DeviceControl,
    private val reservations: AgentRuntimeReservations,
    private val ioDispatcher: CoroutineDispatcher,
    private val openConnection: suspend (String) -> Result<AgentConnection, String>,
) {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val connectionLock = Any()
    private val deviceOwner = deviceControl.register(origin.displayPolicy)
    private val mutableState = MutableStateFlow(ChatState())
    val state = mutableState.asStateFlow()
    private val modelCommands = ConcurrentHashMap<String, CompletableDeferred<Result<Unit, String>>>()
    private val commandIds = AtomicLong()
    private val writerMutex = Mutex()
    private var connection: AgentConnection? = null
    private var writer: BufferedWriter? = null
    private val startup = CompletableDeferred<Result<Unit, String>>()
    private val stderr = StringBuilder()
    private var promptTurn: PromptTurn? = null
    @Volatile private var closed = false

    init {
        scope.launch {
            deviceControl.state
                .map { device ->
                    when (device) {
                        is Readiness.Ready -> false
                        is Readiness.Partial -> deviceOwner in device.state.accessRequiredOwners
                        Readiness.Loading, Readiness.NotSetUp -> false
                    }
                }
                .distinctUntilChanged()
                .collect { requiresAccess ->
                    mutableState.update { it.copy(requiresDeviceControlAccess = requiresAccess) }
                }
        }
        scope.launch {
            var started = false
            var acquired: AgentConnection? = null
            try {
                val opened = withContext(NonCancellable) {
                    openConnection(deviceOwner).also { if (it is Result.Success) acquired = it.value }
                }.getOrElse { fail(it); return@launch }
                synchronized(connectionLock) {
                    if (closed) {
                        opened.close()
                        return@launch
                    }
                    connection = opened
                    writer = opened.output.bufferedWriter()
                }
                opened.errors?.let { errors ->
                    scope.launch {
                        try {
                            errors.bufferedReader().useLines { lines ->
                                lines.forEach { line -> synchronized(stderr) {
                                    stderr.appendLine(line)
                                    if (stderr.length > 4096) stderr.delete(0, stderr.length - 4096)
                                } }
                            }
                        } catch (error: IOException) {
                            if (!closed) fail(error.message ?: "Could not read from the session.")
                        }
                    }
                }
                scope.launch {
                    try {
                        opened.input.bufferedReader().useLines { lines ->
                            lines.forEach { line ->
                                if (line.isNotBlank()) {
                                    val event = decodeSessionEvent(line).getOrElse { fail(it); return@launch }
                                    var released: Job? = null
                                    synchronized(connectionLock) {
                                        val wasResponding = mutableState.value.phase == ChatPhase.Responding
                                        val turn = promptTurn
                                        val initialized = !startup.isCompleted && event.type == "response" && event.command == "get_messages" && event.success
                                        if (initialized) startup.complete(Result.Success(Unit))
                                        val current = mutableState.value
                                        val next = turn?.receive(current, event) ?: current.receive(event)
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
                                    if (event.type == "response" && event.command == "set_model") {
                                        modelCommands.remove(event.id)?.let { result ->
                                            if (event.success) result.complete(Result.Success(Unit))
                                            else result.complete(Result.Failure(event.error ?: "Could not select the model."))
                                        }
                                    }
                                    if (event.type == "fatal") fail(event.error ?: "The agent session stopped.")
                                    if (event.type == "response" && !event.success && !startup.isCompleted) {
                                        fail(event.error ?: "Could not connect to the session.")
                                    }
                                }
                            }
                        }
                        if (!closed) fail("The session stopped. " + synchronized(stderr) { stderr.toString().trim() })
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
                if (!started) {
                    startup.cancel()
                    releaseDeviceOwner()
                    synchronized(connectionLock) {
                        captureResult({ it.message ?: "Could not close the session." }) { acquired?.close(); Unit }.getOrElse { }
                    }
                }
            }
        }
    }

    fun send(prompt: String, images: List<ChatImage> = emptyList(), origin: ConversationOrigin = this.origin): Boolean {
        val id: String
        synchronized(connectionLock) {
            if (closed || (prompt.isBlank() && images.isEmpty()) || !startup.isCompleted || mutableState.value.phase != ChatPhase.Ready || mutableState.value.agentBusy || mutableState.value.selectingModel) return false
            id = nextId()
            val turn = PromptTurn(id, mutableState.value, ChatPrompt(prompt, images.toList()))
            promptTurn = turn
            deviceControl.resume(deviceOwner, origin.displayPolicy)
            mutableState.update { turn.start(it) }
        }
        scope.launch {
            try {
                command(promptCommand(id, prompt, images)).getOrElse { if (!closed) fail(it) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (!closed) fail(error.message ?: "Could not send the prompt.")
            }
        }
        return true
    }

    suspend fun selectModel(model: ModelRef, persist: Boolean = false): Result<Unit, String> {
        val id = nextId()
        val result = CompletableDeferred<Result<Unit, String>>()
        synchronized(connectionLock) {
            if (closed || !startup.isCompleted || mutableState.value.phase !in setOf(ChatPhase.Ready, ChatPhase.Responding) || mutableState.value.selectingModel) return Result.Failure("The session is not ready for model selection.")
            modelCommands[id] = result
            mutableState.update { it.copy(selectingModel = true, error = null) }
        }
        try {
            command(SessionCommand(id, "set_model", model = model, persist = persist)).getOrElse { return Result.Failure(it) }
            return withTimeoutOrNull(60.seconds) { result.await() } ?: Result.Failure("Could not select the model.")
        } finally {
            modelCommands.remove(id)
            mutableState.update { it.copy(selectingModel = false) }
        }
    }

    private fun nextId() = "android-${commandIds.incrementAndGet()}"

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
            try {
                command(SessionCommand(nextId(), "load_history", before = cursor)).getOrElse { message ->
                    if (!closed) mutableState.update { it.copy(loadingHistory = false, historyError = message) }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (!closed) mutableState.update {
                    it.copy(loadingHistory = false, historyError = error.message ?: "Could not load older messages.")
                }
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
        modelCommands.values.forEach { it.complete(Result.Failure(message)) }
        modelCommands.clear()
        releaseDeviceOwner()
        mutableState.update {
            if (it.phase == ChatPhase.Failed) it else (promptTurn?.failure(it) ?: it).copy(
                phase = ChatPhase.Failed, agentBusy = false, error = message, activity = PiActivity.Idle)
        }
        startup.complete(Result.Failure(message))
        synchronized(connectionLock) { captureResult({ it.message ?: "Could not close the session." }) { connection?.close(); Unit }.getOrElse { } }
    }

    suspend fun awaitClosed(sessionId: String): Result<Unit, String> = withContext(NonCancellable) {
        scope.coroutineContext[Job]!!.join()
        reservations.awaitAvailable(sessionId)
    }

    fun close() {
        synchronized(connectionLock) {
            if (closed) return
            closed = true
            modelCommands.values.forEach { it.complete(Result.Failure("The session is closed.")) }
            modelCommands.clear()
            releaseDeviceOwner()
            connection?.close()
            connection = null
            writer = null
        }
        scope.cancel()
    }
}
