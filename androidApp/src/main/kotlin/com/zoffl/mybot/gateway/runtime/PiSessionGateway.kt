package com.zoffl.mybot.gateway.runtime

import com.zoffl.mybot.stateful.chat.ChatControl
import com.zoffl.mybot.stateful.chat.ChatPrompt
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.util.getOrElse
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject

class SessionControlRequest(val id: String, private val response: Deferred<Result<SessionEvent, String>>) {
    suspend fun await(): Result<SessionEvent, String> = response.await()
}

class PiSessionGateway(private val host: AgentHostGateway, ioDispatcher: CoroutineDispatcher) {
    private enum class Phase { New, Opening, Ready, Closed }
    private class Pending(val type: String, val response: CompletableDeferred<Result<SessionEvent, String>>? = null)

    private val lock = Any()
    private val job = SupervisorJob()
    private val scope = CoroutineScope(job + ioDispatcher)
    private val received = Channel<SessionEvent>(Channel.UNLIMITED)
    val events: Flow<SessionEvent> = received.receiveAsFlow()
    private val pending = mutableMapOf<String, Pending>()
    private var phase = Phase.New
    private var worker: AgentWorkerId? = null
    private var failure: String? = null
    private var closure: Result<Unit, String> = Result.Success(Unit)

    fun start(directory: File?, savedId: String, cwd: String, owner: String) {
        synchronized(lock) {
            if (phase != Phase.New) return
            phase = Phase.Opening
        }
        scope.launch {
            var acquired: AgentWorkerId? = null
            try {
                val opened = withContext(NonCancellable) {
                    host.open(savedId, cwd, owner, directory = directory)
                        .also { if (it is Result.Success) acquired = it.value }
                }.getOrElse { fail(it); return@launch }
                currentCoroutineContext().ensureActive()
                synchronized(lock) { worker = opened }
                val history = id()
                enqueue(SessionCommand(id(), "get_state"), startup = true).getOrElse { fail(it); return@launch }
                enqueue(SessionCommand(history, "get_messages"), startup = true).getOrElse { fail(it); return@launch }
                val initialized = CompletableDeferred<Unit>()
                val timeout = scope.launch {
                    if (withTimeoutOrNull(60_000) { initialized.await() } == null) fail("Could not start the session.")
                }
                try {
                    host.events(opened).collect { frame ->
                        val event = decodeSessionEvent(frame.toString()).getOrElse { fail(it); return@collect }
                        if (event.type == "fatal") { fail(event.error ?: "The agent session stopped."); return@collect }
                        synchronized(lock) {
                            if (phase == Phase.Closed) return@synchronized
                            if (event.type == "response") {
                                val request = pending[event.id] ?: return@synchronized
                                if (request.type != event.command) return@synchronized
                                pending.remove(event.id)
                                if (phase == Phase.Opening && !event.success) {
                                    fail(event.error ?: "Could not connect to the session.")
                                    return@synchronized
                                }
                                if (event.id == history) { phase = Phase.Ready; initialized.complete(Unit) }
                                request.response?.complete(Result.Success(event))
                            }
                            received.trySend(event)
                        }
                    }
                    synchronized(lock) { if (phase != Phase.Closed) fail("The agent session stopped.") }
                } finally { timeout.cancel() }
            } catch (cancelled: CancellationException) {
                fail(cancelled.message ?: "Could not start the session.")
                throw cancelled
            } catch (error: Exception) {
                fail(error.message ?: "Could not start the session.")
            } finally {
                withContext(NonCancellable) {
                    acquired?.let { host.close(it); closure = host.awaitClosed(it) }
                    received.close()
                }
            }
        }
    }

    fun prompt(prompt: ChatPrompt): Result<String, String> = enqueue(promptCommand(id(), prompt.text, prompt.images))

    fun steer(prompt: ChatPrompt): Result<String, String> = enqueue(steerCommand(id(), prompt.text, prompt.images))

    fun loadHistory(before: String): Result<String, String> {
        val response = CompletableDeferred<Result<SessionEvent, String>>()
        val result = enqueue(SessionCommand(id(), "load_history", before = before), response = response)
        if (result is Result.Success) scope.launch {
            if (withTimeoutOrNull(60_000) { response.await() } == null) fail("Loading conversation history timed out.")
        }
        return result
    }

    fun requestControl(control: ChatControl): Result<SessionControlRequest, String> {
        val response = CompletableDeferred<Result<SessionEvent, String>>()
        val command = SessionCommand(id(), control.command)
        enqueue(command, response = response).getOrElse { return Result.Failure(it) }
        scope.launch {
            if (withTimeoutOrNull(60_000) { response.await() } == null) {
                fail("The chat control request timed out.")
            }
        }
        return Result.Success(SessionControlRequest(command.id, response))
    }

    private fun enqueue(command: SessionCommand, startup: Boolean = false, response: CompletableDeferred<Result<SessionEvent, String>>? = null): Result<String, String> = synchronized(lock) {
        val opened = worker
        if (opened == null || phase != (if (startup) Phase.Opening else Phase.Ready)) return Result.Failure(failure ?: "The session is not running.")
        pending[command.id] = Pending(command.type, response)
        val frame = appJson.encodeToJsonElement(SessionCommand.serializer(), command) as JsonObject
        host.send(opened, frame).getOrElse {
            pending.remove(command.id)
            return Result.Failure(it)
        }
        Result.Success(command.id)
    }

    private fun fail(message: String) {
        synchronized(lock) {
            if (phase == Phase.Closed) return
            failure = message
            received.trySend(SessionEvent(type = "fatal", error = message))
            close()
        }
    }

    fun close() {
        synchronized(lock) {
            if (phase == Phase.Closed) return
            phase = Phase.Closed
            pending.values.forEach { it.response?.complete(Result.Failure(failure ?: "The session is closed.")) }
            pending.clear()
            worker?.let(host::close)
        }
        scope.cancel()
        received.close()
    }

    suspend fun awaitClosed(): Result<Unit, String> {
        job.join()
        return closure
    }

    private fun id(): String = "android-${UUID.randomUUID()}"
}
