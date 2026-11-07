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
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds

typealias ConversationEventReader = suspend (InputStream, suspend (String) -> Boolean) -> Boolean

class PiSessionRequest(
    val id: String,
    private val completion: CompletableDeferred<Result<SessionEvent, String>>,
) {
    suspend fun await(): Result<SessionEvent, String> = completion.await()
}

class PiSessionGateway(
    private val reservations: AgentRuntimeReservations,
    ioDispatcher: CoroutineDispatcher,
    private val readEvents: ConversationEventReader = ::readConversationEvents,
    private val openConnection: suspend () -> Result<AgentConnection, String>,
) {
    private enum class Phase { New, Opening, Ready, Failed, Closed }

    private data class Pending(
        val command: SessionCommand,
        val completion: CompletableDeferred<Result<SessionEvent, String>>,
        val deliveryStarted: Boolean = false,
    )

    private data class Runtime(
        val phase: Phase = Phase.New,
        val receive: (suspend (SessionEvent) -> Unit)? = null,
        val connection: AgentConnection? = null,
        val pending: Map<String, Pending> = emptyMap(),
        val nextId: Long = 1,
        val startupHistoryId: String? = null,
        val diagnosticTail: String = "",
        val failure: String? = null,
    ) {
        val acceptingEvents: Boolean get() = phase == Phase.Opening || phase == Phase.Ready
    }

    private data class Resources(
        val job: Job,
        val scope: CoroutineScope,
        val writes: Channel<Pending>,
        val startup: CompletableDeferred<Result<Unit, String>>,
    )

    private val mutableRuntime = MutableStateFlow(Runtime())
    private val update: Update<Runtime> = { mutableRuntime.update(it) }
    private val resources = SupervisorJob().let { Resources(it, CoroutineScope(it + ioDispatcher), Channel(Channel.UNLIMITED), CompletableDeferred()) }

    fun start(receive: suspend (SessionEvent) -> Unit) {
        val before = mutableRuntime.getAndUpdate {
            if (it.phase == Phase.New) it.copy(phase = Phase.Opening, receive = receive) else it
        }
        if (before.phase != Phase.New) return
        resources.scope.launch {
            if (withTimeoutOrNull(60.seconds) { resources.startup.await() } == null) fail("Could not start the session.")
        }
        resources.scope.launch { runSession() }
    }

    fun prompt(prompt: ChatPrompt): Result<PiSessionRequest, String> = enqueue {
        promptCommand(it, prompt.text, prompt.images)
    }

    fun steer(prompt: ChatPrompt): Result<PiSessionRequest, String> = enqueue {
        steerCommand(it, prompt.text, prompt.images)
    }

    fun control(control: ChatControl): Result<PiSessionRequest, String> = enqueue(timeout = true) {
        SessionCommand(it, control.command)
    }

    fun loadHistory(before: String): Result<PiSessionRequest, String> = enqueue {
        SessionCommand(it, "load_history", before = before)
    }

    private fun enqueue(
        startup: Boolean = false,
        timeout: Boolean = false,
        command: (String) -> SessionCommand,
    ): Result<PiSessionRequest, String> {
        val phase = if (startup) Phase.Opening else Phase.Ready
        val reservation = mutableRuntime.getAndUpdate {
            if (it.phase == phase) it.copy(nextId = it.nextId + 1) else it
        }
        if (reservation.phase != phase) return Result.Failure(reservation.failure ?: "The session is not running.")
        val id = "android-${reservation.nextId}"
        val pending = Pending(command(id), CompletableDeferred())
        val admitted = mutableRuntime.getAndUpdate {
            if (it.phase == phase) it.copy(pending = it.pending + (id to pending)) else it
        }
        if (admitted.phase != phase) return Result.Failure(admitted.failure ?: "The session is not running.")
        if (!resources.writes.trySend(pending).isSuccess) {
            update { if (this.pending[id] === pending) copy(pending = this.pending - id) else this }
            return Result.Failure("The session is not running.")
        }
        if (timeout) resources.scope.launch {
            if (withTimeoutOrNull(60.seconds) { pending.completion.await() } == null) {
                fail("The chat control request timed out.")
            }
        }
        return Result.Success(PiSessionRequest(pending.command.id, pending.completion))
    }

    private suspend fun runSession() {
        try {
            val connection = acquire().getOrElse { fail(it); return } ?: return
            resources.scope.launch { writeCommands(connection.output) }
            when (val stateRequest = enqueue(startup = true) { SessionCommand(it, "get_state") }) {
                is Result.Failure -> { fail(stateRequest.error); return }
                is Result.Success -> Unit
            }
            val history = enqueue(startup = true) { SessionCommand(it, "get_messages") }.getOrElse { fail(it); return }
            update { if (phase == Phase.Opening) copy(startupHistoryId = history.id) else this }
            connection.errors?.let { errors -> resources.scope.launch { readDiagnostics(errors) } }
            resources.scope.launch { readMessages(connection.input) }
        } catch (cancelled: CancellationException) {
            if (acceptingEvents()) fail(cancelled.message ?: "Could not start the session.")
            throw cancelled
        } catch (error: Exception) {
            fail(error.message ?: "Could not start the session.")
        }
    }

    private suspend fun acquire(): Result<AgentConnection?, String> = withContext(NonCancellable) {
        val opened = openConnection().getOrElse { return@withContext Result.Failure(it) }
        val before = mutableRuntime.getAndUpdate {
            if (it.phase == Phase.Opening) it.copy(connection = opened) else it
        }
        if (before.phase == Phase.Opening) Result.Success(opened)
        else {
            dispose(opened)
            Result.Success(null)
        }
    }

    private suspend fun writeCommands(output: OutputStream) {
        for (pending in resources.writes) {
            if (!acceptingEvents()) return
            val written = captureResult({ it.message ?: "Could not write to the session." }) {
                output.write((appJson.encodeToString(pending.command) + '\n').toByteArray(Charsets.UTF_8))
                output.flush()
            }
            if (written is Result.Failure) {
                if (pending.command.type == "load_history") {
                    if (!deliver(SessionEvent(id = pending.command.id, type = "response", command = "load_history", error = written.error))) return
                } else {
                    fail(written.error)
                    return
                }
            }
        }
    }

    private suspend fun readMessages(input: InputStream) {
        try {
            val ended = readEvents(input) { line ->
                if (line.isBlank()) acceptingEvents()
                else {
                    val event = decodeSessionEvent(line).getOrElse { fail(it); return@readEvents false }
                    deliver(event)
                }
            }
            if (ended) {
                val diagnostic = mutableRuntime.value.diagnosticTail.trim()
                fail("The session stopped. $diagnostic")
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            fail(error.message ?: "Could not read from the session.")
        }
    }

    private suspend fun readDiagnostics(input: InputStream) {
        try {
            BufferedReader(input.reader()).use { reader ->
                for (line in reader.lineSequence()) update {
                    if (acceptingEvents) copy(diagnosticTail = (diagnosticTail + line + '\n').takeLast(4096)) else this
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            fail(error.message ?: "Could not read from the session.")
        }
    }

    private suspend fun deliver(event: SessionEvent): Boolean {
        val current = mutableRuntime.getAndUpdate {
            val pending = event.id?.let { id -> it.pending[id] }
            if (it.acceptingEvents && event.type == "response" && pending != null && pending.command.type == event.command && !pending.deliveryStarted) {
                it.copy(pending = it.pending + (pending.command.id to pending.copy(deliveryStarted = true)))
            } else it
        }
        if (!current.acceptingEvents) return false
        if (event.type == "response") {
            val pending = event.id?.let { current.pending[it] }
            if (pending == null || pending.command.type != event.command || pending.deliveryStarted) return true
        }
        if (event.type == "fatal") {
            fail(event.error ?: "The agent session stopped.", event)
            return false
        }
        if (current.phase == Phase.Opening && event.type == "response" && !event.success) {
            fail(event.error ?: "Could not connect to the session.")
            return false
        }
        if (event.type == "response" && event.command == "get_messages" && event.id == current.startupHistoryId) {
            update { if (phase == Phase.Opening) copy(phase = Phase.Ready) else this }
        }
        current.receive?.invoke(event)
        if (event.type == "response" && event.command == "get_messages" && event.id == current.startupHistoryId) {
            resources.startup.complete(Result.Success(Unit))
        }
        val completed = mutableRuntime.getAndUpdate {
            val pending = event.id?.let { id -> it.pending[id] }?.takeIf { event.type == "response" && it.command.type == event.command }
            if (pending != null) it.copy(pending = it.pending - pending.command.id) else it
        }
        event.id?.let { completed.pending[it] }?.takeIf { event.type == "response" && it.command.type == event.command }?.let { pending ->
            val failure = completed.failure
            pending.completion.complete(if (failure == null && acceptingEvents()) Result.Success(event) else Result.Failure(failure ?: "The session is closed."))
        }
        return acceptingEvents()
    }

    private suspend fun fail(message: String, event: SessionEvent = SessionEvent(type = "fatal", error = message)) {
        val failed = mutableRuntime.getAndUpdate {
            if (it.acceptingEvents) it.copy(phase = Phase.Failed, failure = message, connection = null, pending = emptyMap()) else it
        }
        if (!failed.acceptingEvents) return
        resources.startup.complete(Result.Failure(message))
        resources.writes.cancel()
        dispose(failed.connection)
        try {
            failed.receive?.invoke(event)
        } finally {
            failed.pending.values.forEach { it.completion.complete(Result.Failure(message)) }
            resources.scope.cancel()
        }
    }

    fun close() {
        val closing = mutableRuntime.getAndUpdate {
            if (it.phase != Phase.Closed) it.copy(phase = Phase.Closed, connection = null, pending = emptyMap()) else it
        }
        if (closing.phase == Phase.Closed) return
        resources.startup.complete(Result.Failure(closing.failure ?: "The session is closed."))
        closing.pending.values.forEach { it.completion.complete(Result.Failure(closing.failure ?: "The session is closed.")) }
        resources.writes.cancel()
        dispose(closing.connection)
        resources.scope.cancel()
    }

    suspend fun awaitClosed(sessionId: String): Result<Unit, String> = withContext(NonCancellable) {
        resources.job.join()
        reservations.awaitAvailable(sessionId)
    }

    private fun acceptingEvents(): Boolean = mutableRuntime.value.acceptingEvents

    private fun dispose(connection: AgentConnection?) {
        captureResult({ it.message ?: "Could not close the session." }) { connection?.close(); Unit }.getOrElse { }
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
