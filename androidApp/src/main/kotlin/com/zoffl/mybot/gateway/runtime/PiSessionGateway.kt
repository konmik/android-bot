package com.zoffl.mybot.gateway.runtime

import com.zoffl.mybot.stateful.chat.ChatControl
import com.zoffl.mybot.stateful.chat.ChatPrompt
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.Update
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import java.io.BufferedReader
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds

typealias ConversationEventReader = suspend (InputStream, suspend (String) -> Boolean) -> Boolean

class PiSessionGateway(
    private val reservations: AgentRuntimeReservations,
    ioDispatcher: CoroutineDispatcher,
    private val readEvents: ConversationEventReader = ::readConversationEvents,
    private val openConnection: suspend () -> Result<AgentConnection, String>,
) {
    private enum class Phase { New, Opening, Ready, Failed, Closed }

    private data class ConnectionState(
        val phase: Phase = Phase.New,
        val pending: Map<String, String> = emptyMap(),
        val diagnosticTail: String = "",
        val failure: String? = null,
    ) {
        val active: Boolean get() = phase == Phase.Opening || phase == Phase.Ready
        val ended: Boolean get() = phase == Phase.Failed || phase == Phase.Closed
    }

    private val state = MutableStateFlow(ConnectionState())
    private val update: Update<ConnectionState> = { state.update(it) }
    private val job = SupervisorJob()
    private val scope = CoroutineScope(job + ioDispatcher)
    private val commands = Channel<SessionCommand>(Channel.UNLIMITED)
    private val replies = MutableSharedFlow<Result<SessionEvent, String>>()

    fun start(receive: suspend (SessionEvent) -> Unit) {
        val previous = state.getAndUpdate { if (it.phase == Phase.New) it.copy(phase = Phase.Opening) else it }
        if (previous.phase != Phase.New) return
        scope.launch {
            val failed = state.first { it.phase == Phase.Failed }
            try { receive(SessionEvent(type = "fatal", error = failed.failure)) }
            finally {
                scope.cancel()
            }
        }
        scope.launch {
            val started = withTimeoutOrNull(60.seconds) { state.first { it.phase == Phase.Ready || it.ended } }
            if (started == null) fail("Could not start the session.")
        }
        scope.launch { connect(receive) }
    }

    fun prompt(prompt: ChatPrompt): Result<String, String> = enqueue(promptCommand(id(), prompt.text, prompt.images))

    fun steer(prompt: ChatPrompt): Result<String, String> = enqueue(steerCommand(id(), prompt.text, prompt.images))

    fun loadHistory(before: String): Result<String, String> = enqueue(SessionCommand(id(), "load_history", before = before))

    suspend fun control(control: ChatControl): Result<SessionEvent, String> {
        val command = SessionCommand(id(), control.command)
        val response = replies.onSubscription {
            when (val admitted = enqueue(command)) {
                is Result.Failure -> emit(admitted)
                is Result.Success -> {
                    scope.launch {
                        val completed = withTimeoutOrNull(60.seconds) { state.first { command.id !in it.pending || !it.active } }
                        if (completed == null) fail("The chat control request timed out.")
                    }
                }
            }
        }.filter { it is Result.Failure || it is Result.Success && it.value.id == command.id }
        val stopped: Flow<Result<SessionEvent, String>> = state.mapNotNull {
            if (it.ended) Result.Failure(it.failure ?: "The session is closed.") else null
        }
        return merge(response, stopped).first()
    }

    private fun enqueue(command: SessionCommand, startup: Boolean = false): Result<String, String> {
        update {
            val allowed = if (startup) phase == Phase.Opening else phase == Phase.Ready
            if (allowed) copy(pending = pending + (command.id to command.type)) else this
        }
        if (command.id !in state.value.pending) return Result.Failure(state.value.failure ?: "The session is not running.")
        if (!commands.trySend(command).isSuccess) {
            update { copy(pending = pending - command.id) }
            return Result.Failure("The session is not running.")
        }
        return Result.Success(command.id)
    }

    private suspend fun connect(receive: suspend (SessionEvent) -> Unit) {
        val context = currentCoroutineContext()
        try {
            withContext(NonCancellable) {
                val connection = openConnection().getOrElse { fail(it); return@withContext }
                try { withContext(context) { communicate(connection, receive) } }
                finally { dispose(connection) }
            }
        } catch (cancelled: CancellationException) {
            fail(cancelled.message ?: "Could not start the session.")
            throw cancelled
        } catch (error: Exception) {
            fail(error.message ?: "Could not start the session.")
        }
    }

    private suspend fun communicate(connection: AgentConnection, receive: suspend (SessionEvent) -> Unit): Unit = coroutineScope {
        val closer = launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() }
            finally { dispose(connection) }
        }
        try {
            when (val initial = enqueue(SessionCommand(id(), "get_state"), startup = true)) {
                is Result.Failure -> { fail(initial.error); return@coroutineScope }
                is Result.Success -> Unit
            }
            val history = enqueue(SessionCommand(id(), "get_messages"), startup = true).getOrElse { fail(it); return@coroutineScope }
            merge(diagnostics(connection.errors), write(connection.output), read(connection.input)).collect { event ->
                deliver(event, history, receive)
            }
        } finally { closer.cancel() }
    }

    private fun read(input: InputStream): Flow<SessionEvent> = flow {
        val ended = readEvents(input) { line ->
            if (line.isNotBlank()) {
                val event = decodeSessionEvent(line).getOrElse {
                    emit(SessionEvent(type = "fatal", error = it))
                    return@readEvents false
                }
                emit(event)
                if (event.type == "fatal") return@readEvents false
            }
            state.value.active
        }
        if (ended && state.value.active) emit(SessionEvent(type = "fatal", error = "The session stopped. " + state.value.diagnosticTail.trim()))
    }.catch { if (state.value.active) emit(SessionEvent(type = "fatal", error = it.message ?: "Could not read from the session.")) }

    private fun write(output: OutputStream): Flow<SessionEvent> = flow {
        for (command in commands) {
            if (!state.value.active) return@flow
            val written = captureResult({ it.message ?: "Could not write to the session." }) {
                output.write((appJson.encodeToString(command) + '\n').toByteArray(Charsets.UTF_8))
                output.flush()
            }
            if (written is Result.Failure) {
                if (command.type == "load_history") emit(SessionEvent(id = command.id, type = "response", command = command.type, error = written.error))
                else { fail(written.error); return@flow }
            }
        }
    }

    private fun diagnostics(input: InputStream?): Flow<SessionEvent> = flow<SessionEvent> {
        if (input != null) BufferedReader(input.reader()).use { reader ->
            for (line in reader.lineSequence()) update {
                if (active) copy(diagnosticTail = (diagnosticTail + line + '\n').takeLast(4096)) else this
            }
        }
    }.catch { fail(it.message ?: "Could not read from the session.") }

    private suspend fun deliver(event: SessionEvent, history: String, receive: suspend (SessionEvent) -> Unit) {
        val current = state.value
        if (!current.active) return
        if (event.type == "fatal") { fail(event.error ?: "The agent session stopped."); return }
        if (event.type == "response" && (event.id == null || current.pending[event.id] != event.command)) return
        if (current.phase == Phase.Opening && event.type == "response" && !event.success) {
            fail(event.error ?: "Could not connect to the session.")
            return
        }
        val initialized = event.type == "response" && event.id == history
        if (initialized) update { if (phase == Phase.Opening) copy(phase = Phase.Ready) else this }
        receive(event)
        update {
            if (!active) this else copy(pending = if (event.type == "response" && event.id != null) pending - event.id else pending)
        }
        if (event.type == "response" && state.value.active) replies.emit(Result.Success(event))
    }

    private fun fail(message: String) {
        update { if (active) copy(phase = Phase.Failed, failure = message, pending = emptyMap()) else this }
    }

    fun close() {
        update { copy(phase = Phase.Closed, pending = emptyMap()) }
        commands.cancel()
        scope.cancel()
    }

    suspend fun awaitClosed(sessionId: String): Result<Unit, String> = withContext(NonCancellable) {
        job.join()
        reservations.awaitAvailable(sessionId)
    }

    private fun id(): String = "android-${UUID.randomUUID()}"

    private fun dispose(connection: AgentConnection) {
        captureResult({ it.message ?: "Could not close the session." }) { connection.close(); Unit }.getOrElse { }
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
