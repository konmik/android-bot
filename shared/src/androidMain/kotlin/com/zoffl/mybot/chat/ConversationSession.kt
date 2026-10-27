package com.zoffl.mybot.chat

import android.app.Application
import com.zoffl.mybot.runtime.promptCommand
import com.zoffl.mybot.runtime.receive
import com.zoffl.mybot.runtime.AgentConnection
import com.zoffl.mybot.runtime.AgentEnvironment
import com.zoffl.mybot.runtime.SessionCommand
import com.zoffl.mybot.runtime.decodeSessionEvent
import com.zoffl.mybot.runtime.PromptTurn
import com.zoffl.mybot.serialization.appJson
import com.zoffl.mybot.device.DeviceControl
import java.io.BufferedWriter
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import com.zoffl.mybot.runtime.AgentRuntime
import kotlinx.coroutines.cancel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString

class ConversationSession internal constructor(
    private val origin: ConversationOrigin = ConversationOrigin.OpenChat,
    private val openConnection: suspend (String) -> AgentConnection,
) {
    constructor(
        application: Application,
        directory: File? = null,
        sessionId: String? = null,
        linuxDirectory: String? = null,
        origin: ConversationOrigin,
    ) : this(origin, { owner ->
        val environment = AgentEnvironment(application)
        environment.open(directory, sessionId ?: environment.defaultSessionId(), owner, linuxDirectory)
    })

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val connectionLock = Any()
    private val deviceOwner = DeviceControl.register(origin.displayPolicy)
    private val mutableState = MutableStateFlow(ChatState())
    val state = mutableState.asStateFlow()
    private val modelCommands = java.util.concurrent.ConcurrentHashMap<String, CompletableDeferred<Unit>>()
    private val commandIds = AtomicLong()
    private val writerMutex = Mutex()
    private var connection: AgentConnection? = null
    private var writer: BufferedWriter? = null
    private val startup = CompletableDeferred<Unit>()
    private val stderr = StringBuilder()
    private var promptTurn: PromptTurn? = null
    @Volatile private var closed = false

    init {
        scope.launch {
            DeviceControl.accessRequiredOwners
                .map { deviceOwner in it }
                .distinctUntilChanged()
                .collect { requiresAccess ->
                    mutableState.update { it.copy(requiresDeviceControlAccess = requiresAccess) }
                }
        }
        scope.launch {
            try {
                val opened = withContext(NonCancellable) {
                    openConnection(deviceOwner)
                }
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
                        } catch (error: java.io.IOException) {
                            if (!closed) fail(error.message ?: "Could not read from the session.")
                        }
                    }
                }
                scope.launch {
                    try {
                        opened.input.bufferedReader().useLines { lines ->
                            lines.forEach { line ->
                                if (line.isNotBlank()) {
                                    val event = decodeSessionEvent(line)
                                    var released: Job? = null
                                    synchronized(connectionLock) {
                                        val wasResponding = mutableState.value.phase == ChatPhase.Responding
                                        val turn = promptTurn
                                        val initialized = !startup.isCompleted && event.type == "response" && event.command == "get_messages" && event.success
                                        if (initialized) startup.complete(Unit)
                                        val current = mutableState.value
                                        val next = if (turn == null) current.receive(event) else turn.receive(current, event)
                                        val result = when {
                                            initialized -> next.copy(phase = if (event.data?.isStreaming == true || event.data?.isBusy == true) ChatPhase.Responding else ChatPhase.Ready)
                                            !startup.isCompleted -> next.copy(phase = ChatPhase.Starting)
                                            else -> next
                                        }
                                        val published = if (wasResponding && result.phase == ChatPhase.Ready) {
                                            released = DeviceControl.finish(deviceOwner)
                                            result.copy(phase = ChatPhase.Responding)
                                        } else result
                                        mutableState.update { published.copy(requiresDeviceControlAccess = it.requiresDeviceControlAccess) }
                                        if (turn?.complete == true) promptTurn = null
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
                                            if (event.success) result.complete(Unit)
                                            else result.completeExceptionally(IllegalStateException(event.error ?: "Could not select the model."))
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
                    } catch (error: Exception) {
                        if (!closed) fail(error.message ?: "Could not read from the session.")
                    }
                }
                command(SessionCommand(nextId(), "get_state"))
                command(SessionCommand(nextId(), "get_messages"))
                withTimeout(60_000) { startup.await() }
            } catch (error: Exception) {
                DeviceControl.unregister(deviceOwner)
                if (!closed) {
                    fail(error.message ?: "Could not start the session.")
                    synchronized(connectionLock) { connection?.close() }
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
            DeviceControl.resume(deviceOwner, origin.displayPolicy)
            mutableState.update { turn.start(it) }
        }
        scope.launch {
            try {
                command(promptCommand(id, prompt, images))
            } catch (error: Exception) {
                if (!closed) fail(error.message ?: "Could not send the prompt.")
            }
        }
        return true
    }

    suspend fun selectModel(model: com.zoffl.mybot.settings.ModelRef, persist: Boolean = false) {
        val id = nextId()
        val result = CompletableDeferred<Unit>()
        synchronized(connectionLock) {
            check(!closed && startup.isCompleted && mutableState.value.phase in setOf(ChatPhase.Ready, ChatPhase.Responding) && !mutableState.value.selectingModel) { "The session is not ready for model selection." }
            modelCommands[id] = result
            mutableState.update { it.copy(selectingModel = true, error = null) }
        }
        try {
            command(SessionCommand(id, "set_model", model = model, persist = persist))
            withTimeout(60_000) { result.await() }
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
                command(SessionCommand(nextId(), "load_history", before = cursor))
            } catch (error: Exception) {
                if (!closed) mutableState.update {
                    it.copy(loadingHistory = false, historyError = error.message ?: "Could not load older messages.")
                }
            }
        }
    }

    private suspend fun command(command: SessionCommand) = writerMutex.withLock {
        val output = checkNotNull(writer) { "The session is not running." }
        output.write(appJson.encodeToString(command))
        output.newLine()
        output.flush()
    }

    private fun fail(message: String) {
        modelCommands.values.forEach { it.completeExceptionally(IllegalStateException(message)) }
        modelCommands.clear()
        DeviceControl.unregister(deviceOwner)
        mutableState.update {
            if (it.phase == ChatPhase.Failed) it else (promptTurn?.failure(it) ?: it).copy(
                phase = ChatPhase.Failed, agentBusy = false, error = message, activity = PiActivity.Idle)
        }
        startup.completeExceptionally(IllegalStateException(message))
        synchronized(connectionLock) { runCatching { connection?.close() } }
    }

    internal suspend fun awaitClosed(sessionId: String) = withContext(NonCancellable) {
        scope.coroutineContext[Job]!!.join()
        AgentRuntime.awaitAvailable(sessionId)
    }

    fun close() {
        synchronized(connectionLock) {
            if (closed) return
            closed = true
            modelCommands.values.forEach { it.completeExceptionally(IllegalStateException("The session is closed.")) }
            modelCommands.clear()
            DeviceControl.unregister(deviceOwner)
            connection?.close()
            connection = null
            writer = null
        }
        scope.cancel()
    }
}
