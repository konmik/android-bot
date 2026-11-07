package com.zoffl.mybot.stateful.chat

import com.zoffl.mybot.gateway.runtime.AgentConnection
import com.zoffl.mybot.gateway.runtime.AgentRuntimeReservations
import com.zoffl.mybot.gateway.runtime.SessionCommand
import com.zoffl.mybot.gateway.runtime.decodeSessionEvent
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.Transform
import com.zoffl.mybot.util.Update
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds

typealias ConversationEventReader = suspend (InputStream, suspend (String) -> Boolean) -> Boolean

class ConversationSession(
    private val origin: ConversationOrigin = ConversationOrigin.OpenChat,
    private val deviceControl: AndroidDeviceControl,
    private val reservations: AgentRuntimeReservations,
    ioDispatcher: CoroutineDispatcher,
    private val readEvents: ConversationEventReader = ::readConversationEvents,
    private val openConnection: suspend (String) -> Result<AgentConnection, String>,
) {
    private data class CommandWrite(val command: SessionCommand, val completion: CompletableDeferred<Result<Unit, String>>? = null)
    private data class Applied(val accepted: Boolean, val cleanup: Job? = null)
    private data class Transport(val connection: AgentConnection, val writer: BufferedWriter)

    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val connectionLock = Any()
    private val deviceOwner = deviceControl.register(origin.displayPolicy)
    private val mutableState = MutableStateFlow(ConversationState())
    val state: StateFlow<ConversationState> = mutableState.asStateFlow()
    private val updateState: Update<ConversationState> = { transform ->
        mutableState.update(transform)
    }
    private val commands = Channel<CommandWrite>(Channel.UNLIMITED)
    private var transport: Transport? = null
    private val startup = CompletableDeferred<Result<Unit, String>>()
    private val controlCompletions = mutableMapOf<String, CompletableDeferred<Boolean>>()

    init {
        scope.launch {
            for (queued in commands) {
                val written = command(queued.command)
                queued.completion?.complete(written)
                if (written is Result.Failure) {
                    if (queued.command.type == "load_history") {
                        applyUpdate { this.state.historyWriteFailed(written.error) }
                    } else {
                        fail(written.error)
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
            .onEach { required -> applyUpdate { this.state.accessChanged(required) } }
            .launchIn(scope)
        scope.launch {
            var started = false
            var acquired: AgentConnection? = null
            try {
                val opened = withContext(NonCancellable) {
                    openConnection(deviceOwner).also { if (it is Result.Success) acquired = it.value }
                }.getOrElse { fail(it); return@launch }
                val installed = synchronized(connectionLock) {
                    if (!mutableState.value.canInstallConnection) false
                    else {
                        transport = Transport(opened, BufferedWriter(opened.output.writer()))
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
                                    updateState { appendDiagnostic(line) }
                                }
                            }
                        } catch (error: IOException) {
                            fail(error.message ?: "Could not read from the session.")
                        }
                    }
                }
                scope.launch {
                    try {
                        val ended = readEvents(opened.input) { line ->
                            if (line.isNotBlank()) {
                                val event = decodeSessionEvent(line).getOrElse { fail(it); return@readEvents false }
                                applyUpdate { this.state.receive(event) }.cleanup?.join()
                            }
                            !mutableState.value.terminal
                        }
                        if (ended) fail("The session stopped. " + mutableState.value.diagnosticTail.trim())
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        fail(error.message ?: "Could not read from the session.")
                    }
                }
                val ready = withTimeoutOrNull(60.seconds) { startup.await() } ?: Result.Failure("Could not start the session.")
                ready.getOrElse { fail(it); return@launch }
                started = true
            } catch (cancelled: CancellationException) {
                startup.cancel(cancelled)
                fail(cancelled.message ?: "Could not start the session.")
                throw cancelled
            } catch (error: Exception) {
                fail(error.message ?: "Could not start the session.")
            } finally {
                if (!started) {
                    startup.cancel()
                    releaseDeviceOwner()
                    captureResult({ it.message ?: "Could not close the session." }) { acquired?.close(); Unit }.getOrElse { }
                }
            }
        }
    }

    @IgnorableReturnValue
    private fun applyUpdate(transform: Transform<ConversationTransition>): Applied {
        var stopped: AgentConnection? = null
        val applied = synchronized(connectionLock) {
            val transition = ConversationTransition(mutableState.value).transform()
            for (action in transition.actions) {
                if (action is ConversationAction.Enqueue && !commands.trySend(CommandWrite(action.command)).isSuccess) return@synchronized Applied(false)
            }
            updateState { ConversationTransition(this).transform().state }
            var cleanup: Job? = null
            for (action in transition.actions) {
                when (action) {
                    is ConversationAction.Enqueue -> Unit
                    is ConversationAction.ResumeDevice -> deviceControl.resume(deviceOwner, action.origin.displayPolicy)
                    is ConversationAction.FinishDevice -> {
                        val released = deviceControl.finish(deviceOwner)
                        cleanup = scope.launch {
                            released.join()
                            applyUpdate { this.state.cleanupFinished(action.id) }
                        }
                    }
                    is ConversationAction.CompleteStartup -> startup.complete(action.result)
                    is ConversationAction.CompleteControl -> controlCompletions.remove(action.id)?.complete(action.success)
                    ConversationAction.ReleaseDevice -> deviceControl.unregister(deviceOwner)
                    ConversationAction.CloseConnection -> {
                        stopped = transport?.connection
                        transport = null
                    }
                    ConversationAction.CloseCommands -> commands.close()
                    ConversationAction.CancelScope -> scope.cancel()
                }
            }
            Applied(transition.accepted, cleanup)
        }
        captureResult({ it.message ?: "Could not close the session." }) { stopped?.close(); Unit }.getOrElse { }
        return applied
    }

    fun send(prompt: String, images: List<ChatImage> = emptyList(), origin: ConversationOrigin = this.origin): Boolean {
        val id = nextId()
        val submitted = ChatPrompt(prompt, images.toList())
        return applyUpdate { this.state.send(id, submitted, origin) }.accepted
    }

    private fun nextId(): String {
        val previous = mutableState.getAndUpdate { it.advanceCommandId() }
        return "android-${previous.nextCommandId}"
    }

    fun steer(prompt: String, images: List<ChatImage> = emptyList()): Boolean {
        val id = nextId()
        val submitted = ChatPrompt(prompt, images.toList())
        return applyUpdate { this.state.steer(id, submitted) }.accepted
    }

    suspend fun control(action: ChatControl): Boolean {
        val id = nextId()
        val completion = synchronized(connectionLock) {
            if (!applyUpdate { this.state.requestControl(id, action) }.accepted) return false
            CompletableDeferred<Boolean>().also { controlCompletions[id] = it }
        }
        scope.launch {
            if (withTimeoutOrNull(60.seconds) { completion.await() } == null) applyUpdate { this.state.controlTimedOut(id) }
        }
        return completion.await()
    }

    fun loadOlder() {
        val id = nextId()
        applyUpdate { this.state.loadHistory(id) }
    }

    private suspend fun writeStartupCommand(command: SessionCommand): Result<Unit, String> {
        val completion = CompletableDeferred<Result<Unit, String>>()
        commands.send(CommandWrite(command, completion))
        return completion.await()
    }

    private fun command(command: SessionCommand): Result<Unit, String> {
        val output = synchronized(connectionLock) { transport?.writer?.takeUnless { mutableState.value.terminal } }
            ?: return Result.Failure("The session is not running.")
        return captureResult({ it.message ?: "Could not write to the session." }) {
            output.write(appJson.encodeToString(command))
            output.newLine()
            output.flush()
        }
    }

    private fun releaseDeviceOwner() {
        applyUpdate { this.state.releaseDevice() }
    }

    private fun fail(message: String) {
        applyUpdate { this.state.fail(message) }
    }

    suspend fun awaitClosed(sessionId: String): Result<Unit, String> = withContext(NonCancellable) {
        scope.coroutineContext[Job]!!.join()
        reservations.awaitAvailable(sessionId)
    }

    fun close() {
        applyUpdate { this.state.close() }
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
