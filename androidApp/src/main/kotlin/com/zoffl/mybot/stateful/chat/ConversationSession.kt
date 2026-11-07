package com.zoffl.mybot.stateful.chat

import com.zoffl.mybot.gateway.runtime.AgentConnection
import com.zoffl.mybot.gateway.runtime.AgentRuntimeReservations
import com.zoffl.mybot.gateway.runtime.SessionCommand
import com.zoffl.mybot.gateway.runtime.SessionEvent
import com.zoffl.mybot.gateway.runtime.promptCommand
import com.zoffl.mybot.gateway.runtime.steerCommand
import com.zoffl.mybot.gateway.runtime.decodeSessionEvent
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.util.Result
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
import kotlinx.coroutines.flow.first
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
    private data class Transport(val connection: AgentConnection, val writer: BufferedWriter)

    private data class Resources(
        val deviceOwner: String?,
        val transport: Transport? = null,
        val controlCompletions: Map<String, CompletableDeferred<Boolean>> = emptyMap(),
    )

    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val connectionLock = Any()
    private var resources = Resources(deviceControl.register(origin.displayPolicy))
    private val mutableState = MutableStateFlow(ConversationState())
    val state: StateFlow<ConversationState> = mutableState.asStateFlow()
    private val updateState: Update<ConversationState> = { transform ->
        mutableState.update(transform)
    }
    private val commands = Channel<CommandWrite>(Channel.UNLIMITED)
    private val startup = CompletableDeferred<Result<Unit, String>>()

    init {
        scope.launch {
            state.map { it.stage }.distinctUntilChanged().collect { stage ->
                when (stage) {
                    ConversationStage.Starting -> Unit
                    ConversationStage.Active -> startup.complete(Result.Success(Unit))
                    is ConversationStage.Releasing -> {
                        startup.complete(Result.Success(Unit))
                        finishDevice(stage)
                    }
                    ConversationStage.Failed -> finishSession(state.value.chat.error ?: "The session failed.")
                    ConversationStage.Closed -> {
                        commands.close()
                        finishSession(state.value.chat.error ?: "The session is closed.")
                        scope.cancel()
                    }
                }
            }
        }
        scope.launch {
            for (queued in commands) {
                val written = command(queued.command)
                queued.completion?.complete(written)
                if (written is Result.Failure) {
                    if (queued.command.type == "load_history") {
                        updateState { historyWriteFailed(written.error) }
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
                    is Readiness.Partial -> synchronized(connectionLock) { resources.deviceOwner }
                        ?.let { it in device.state.accessRequiredOwners } == true
                    Readiness.Loading, Readiness.NotSetUp -> false
                }
            }
            .distinctUntilChanged()
            .onEach { required -> updateState { accessChanged(required) } }
            .launchIn(scope)
        scope.launch {
            var started = false
            var acquired: AgentConnection? = null
            try {
                val owner = synchronized(connectionLock) { resources.deviceOwner } ?: return@launch
                val opened = withContext(NonCancellable) {
                    openConnection(owner).also { if (it is Result.Success) acquired = it.value }
                }.getOrElse { fail(it); return@launch }
                val installed = synchronized(connectionLock) {
                    if (!mutableState.value.canInstallConnection) false
                    else {
                        resources = resources.copy(transport = Transport(opened, BufferedWriter(opened.output.writer())))
                        acquired = null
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
                                receive(event)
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

    private fun finishSession(message: String) {
        startup.complete(Result.Failure(message))
        val completions = synchronized(connectionLock) {
            resources.controlCompletions.values.toList().also { resources = resources.copy(controlCompletions = emptyMap()) }
        }
        completions.forEach { it.complete(false) }
        releaseDeviceOwner()
        closeConnection()
    }

    private fun closeConnection() {
        val stopped = synchronized(connectionLock) {
            resources.transport?.connection.also { resources = resources.copy(transport = null) }
        }
        captureResult({ it.message ?: "Could not close the session." }) { stopped?.close(); Unit }.getOrElse { }
    }

    private fun completeControl(id: String, success: Boolean) {
        val completion = synchronized(connectionLock) {
            resources.controlCompletions[id].also { resources = resources.copy(controlCompletions = resources.controlCompletions - id) }
        }
        completion?.complete(success)
    }

    private fun finishDevice(cleanup: ConversationStage.Releasing) {
        val released = synchronized(connectionLock) {
            if (state.value.stage != cleanup) return
            resources.deviceOwner?.let { deviceControl.finish(it) }
        } ?: return
        scope.launch {
            released.join()
            synchronized(connectionLock) {
                val before = mutableState.getAndUpdate { it.cleanupFinished(cleanup.id) }
                if (before.stage == cleanup) cleanup.completion?.let { completeControl(it.id, it.success) }
            }
        }
    }

    private suspend fun receive(event: SessionEvent) {
        val after = synchronized(connectionLock) {
            val before = mutableState.getAndUpdate { it.receive(event) }
            val received = before.receive(event)
            if (!before.terminal && received.stage !is ConversationStage.Releasing) {
                before.control?.takeIf { event.type == "response" && event.id == it.id && event.command == it.action.command }
                    ?.let { completeControl(it.id, event.success) }
            }
            received
        }
        val cleanup = after.stage as? ConversationStage.Releasing
        if (cleanup != null) state.first { (it.stage as? ConversationStage.Releasing)?.id != cleanup.id }
    }

    @IgnorableReturnValue
    private fun enqueue(command: SessionCommand): Boolean {
        val accepted = commands.trySend(CommandWrite(command)).isSuccess
        if (!accepted) fail("The session is not running.")
        return accepted
    }

    fun send(prompt: String, images: List<ChatImage> = emptyList(), origin: ConversationOrigin = this.origin): Boolean = synchronized(connectionLock) {
        val id = nextId()
        val submitted = ChatPrompt(prompt, images.toList())
        val before = mutableState.getAndUpdate { it.send(id, submitted) }
        if (before.send(id, submitted) === before) return@synchronized false
        resources.deviceOwner?.let { deviceControl.resume(it, origin.displayPolicy) }
        enqueue(promptCommand(id, submitted.text, submitted.images))
    }

    private fun nextId(): String {
        val previous = mutableState.getAndUpdate { it.advanceCommandId() }
        return "android-${previous.nextCommandId}"
    }

    fun steer(prompt: String, images: List<ChatImage> = emptyList()): Boolean = synchronized(connectionLock) {
        val id = nextId()
        val submitted = ChatPrompt(prompt, images.toList())
        val before = mutableState.getAndUpdate { it.steer(id, submitted) }
        if (before.steer(id, submitted) === before) return@synchronized false
        enqueue(steerCommand(id, submitted.text, submitted.images))
    }

    suspend fun control(action: ChatControl): Boolean {
        val id = nextId()
        val completion = synchronized(connectionLock) {
            val pending = CompletableDeferred<Boolean>()
            resources = resources.copy(controlCompletions = resources.controlCompletions + (id to pending))
            val before = mutableState.getAndUpdate { it.requestControl(id, action) }
            if (before.requestControl(id, action) === before) {
                resources = resources.copy(controlCompletions = resources.controlCompletions - id)
                return false
            }
            enqueue(SessionCommand(id, action.command))
            pending
        }
        scope.launch {
            if (withTimeoutOrNull(60.seconds) { completion.await() } == null) updateState { controlTimedOut(id) }
        }
        return completion.await()
    }

    fun loadOlder() {
        synchronized(connectionLock) {
            val id = nextId()
            val before = mutableState.getAndUpdate { it.loadHistory() }
            if (before.loadHistory() !== before) enqueue(SessionCommand(id, "load_history", before = before.chat.historyCursor))
        }
    }

    private suspend fun writeStartupCommand(command: SessionCommand): Result<Unit, String> {
        val completion = CompletableDeferred<Result<Unit, String>>()
        commands.send(CommandWrite(command, completion))
        return completion.await()
    }

    private fun command(command: SessionCommand): Result<Unit, String> {
        val output = synchronized(connectionLock) { resources.transport?.writer?.takeUnless { mutableState.value.terminal } }
            ?: return Result.Failure("The session is not running.")
        return captureResult({ it.message ?: "Could not write to the session." }) {
            output.write(appJson.encodeToString(command))
            output.newLine()
            output.flush()
        }
    }

    private fun releaseDeviceOwner() {
        val owner = synchronized(connectionLock) {
            resources.deviceOwner.also { resources = resources.copy(deviceOwner = null) }
        } ?: return
        deviceControl.unregister(owner)
    }

    private fun fail(message: String) {
        updateState { fail(message) }
    }

    suspend fun awaitClosed(sessionId: String): Result<Unit, String> = withContext(NonCancellable) {
        scope.coroutineContext[Job]!!.join()
        reservations.awaitAvailable(sessionId)
    }

    fun close() {
        updateState { close() }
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
