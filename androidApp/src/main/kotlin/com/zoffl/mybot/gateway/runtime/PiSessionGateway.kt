package com.zoffl.mybot.gateway.runtime

import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.stateful.chat.ChatControl
import com.zoffl.mybot.stateful.chat.ChatPrompt
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.getOrElse
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

class PiSessionGateway(private val host: AgentHostGateway, dispatcher: CoroutineDispatcher) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val lock = Any()
    private val received = Channel<SessionEvent>(64)
    private var failure: String? = null
    val events: Flow<SessionEvent> = flow {
        for (event in received) emit(event)
        synchronized(lock) { failure }?.let { emit(SessionEvent(type = "fatal", error = it)) }
    }
    private class Request(val command: String, var deadline: Job? = null)

    private val pending = mutableMapOf<String, Request>()
    private var sequence = 0L
    private var session: AgentSessionId? = null
    private var run: Job? = null
    private var startupDeadline: Job? = null
    private var closing = false
    private var closure: Result<Unit, String> = Result.Success(Unit)

    fun start(directory: File?, savedId: String, cwd: String, owner: String, displayPolicy: DisplayPolicy) {
        synchronized(lock) {
            if (closing || run != null) return
            val job = scope.launch(start = CoroutineStart.LAZY) { serve(directory, savedId, cwd, owner, displayPolicy) }
            run = job
            startupDeadline = scope.launch {
                delay(60_000)
                synchronized(lock) {
                    if (startupDeadline != null) stop("Could not start the session.")
                }
            }
            job.start()
        }
    }

    private suspend fun serve(directory: File?, savedId: String, cwd: String, owner: String, displayPolicy: DisplayPolicy) {
        var acquired: AgentSessionId? = null
        try {
            val opened = host.open(savedId, cwd, owner, displayPolicy, directory = directory).getOrElse {
                synchronized(lock) { stop(it) }
                return
            }
            acquired = opened
            synchronized(lock) {
                if (closing) return
                session = opened
            }
            host.events(opened).collect { frame ->
                val decoded = frame.flatMap(::decodeSessionEvent)
                synchronized(lock) {
                    if (!closing) when (decoded) {
                        is Result.Failure -> stop(decoded.error)
                        is Result.Success -> receive(decoded.value)
                    }
                }
            }
            synchronized(lock) { stop("The agent session stopped.") }
        } catch (cancelled: CancellationException) {
            synchronized(lock) { stop(cancelled.message ?: "The session was cancelled.") }
            throw cancelled
        } catch (error: Exception) {
            synchronized(lock) { stop(error.message ?: "Could not start the session.") }
        } finally {
            if (acquired != null) withContext(NonCancellable) {
                val result = try {
                    host.close(acquired)
                    host.awaitClosed(acquired)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Result.Failure(error.message ?: "Could not close the agent session.")
                }
                synchronized(lock) { closure = result }
            }
        }
    }

    fun prompt(prompt: ChatPrompt): Result<String, String> = synchronized(lock) {
        enqueue { promptCommand(it, prompt.text, prompt.images) }
    }

    fun steer(prompt: ChatPrompt): Result<String, String> = synchronized(lock) {
        enqueue { steerCommand(it, prompt.text, prompt.images) }
    }

    fun loadHistory(cursor: String): Result<String, String> = synchronized(lock) {
        enqueue(timeout = "The chat history request timed out.") { SessionCommand(it, "load_history", before = cursor) }
    }

    fun requestControl(action: ChatControl): Result<String, String> = synchronized(lock) {
        val operation = SessionOperation.entries.single { it.control == action }
        enqueue(timeout = "The chat control request timed out.") { SessionCommand(it, operation.command) }
    }

    private fun enqueue(timeout: String? = null, command: (String) -> SessionCommand): Result<String, String> {
        val active = session ?: return Result.Failure("The session is closed.")
        val request = command((++sequence).toString())
        val expected = Request(request.type)
        pending[request.id] = expected
        if (timeout != null) expected.deadline = scope.launch {
            delay(60_000)
            synchronized(lock) { if (pending[request.id] === expected) stop(timeout) }
        }
        val payload = appJson.encodeToJsonElement(SessionCommand.serializer(), request) as JsonObject
        host.send(active, payload).getOrElse {
            pending.remove(request.id)?.deadline?.cancel()
            return Result.Failure(it)
        }
        if (closing) return Result.Failure("The session is closed.")
        return Result.Success(request.id)
    }

    private fun receive(event: SessionEvent) {
        if (event.isSnapshot) {
            startupDeadline?.cancel()
            startupDeadline = null
        }
        if (event.type == "response") {
            if (pending[event.id]?.command != event.command) return
            pending.remove(event.id)?.deadline?.cancel()
            if (event.success && event.operation?.control != null) {
                pending.values.removeAll { request ->
                    (request.command in setOf("prompt", "steer", "load_history")).also { removed ->
                        if (removed) request.deadline?.cancel()
                    }
                }
            }
        }
        if (received.trySend(event).isFailure) stop("The conversation event queue is full.")
    }

    private fun stop(error: String?) {
        if (closing) return
        closing = true
        session = null
        pending.clear()
        failure = error
        received.close()
        scope.cancel()
    }

    fun close() {
        synchronized(lock) { stop(null) }
    }

    suspend fun awaitClosed(): Result<Unit, String> {
        scope.coroutineContext.job.join()
        return synchronized(lock) { closure }
    }
}
