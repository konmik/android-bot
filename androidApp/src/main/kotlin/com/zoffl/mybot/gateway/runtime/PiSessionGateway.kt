package com.zoffl.mybot.gateway.runtime

import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.getOrElse
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject

class PiSessionGateway(private val host: AgentHostGateway, dispatcher: CoroutineDispatcher) {
    private val scope = CoroutineScope(Job() + dispatcher)
    private val lock = Any()
    private val received = Channel<PiSessionEvent>(64)
    private class PendingRequest(val command: String, var deadline: Job? = null)

    private val pending = mutableMapOf<String, PendingRequest>()
    private var sequence = 0L
    private var session: HostSessionKey? = null
    private var run: Job? = null
    private var startupDeadline: Job? = null
    private var started = false
    private var closing = false
    private var failure: String? = null
    private var closure: Result<Unit, String> = Result.Success(Unit)

    fun open(directory: File?, savedId: String, cwd: String, owner: String, displayPolicy: DisplayPolicy): Flow<PiSessionEvent> = flow {
        val active = synchronized(lock) {
            if (closing || started) return@flow
            started = true
            val job = scope.launch(start = CoroutineStart.LAZY) { serve(directory, savedId, cwd, owner, displayPolicy) }
            run = job
            startupDeadline = scope.launch {
                delay(60_000)
                synchronized(lock) { if (startupDeadline != null) stop("Could not start the session.") }
            }
            job
        }
        active.start()
        try {
            for (event in received) emit(event)
            synchronized(lock) { failure }?.let { emit(PiSessionEvent.Fatal(it)) }
        } finally {
            close()
        }
    }

    private suspend fun serve(directory: File?, savedId: String, cwd: String, owner: String, displayPolicy: DisplayPolicy) {
        var acquired: HostSessionKey? = null
        try {
            val opened = host.openSession(savedId, cwd, owner, displayPolicy, directory = directory).getOrElse {
                synchronized(lock) { stop(it) }
                return
            }
            acquired = opened
            synchronized(lock) {
                if (closing) return
                session = opened
            }
            host.events(opened).collect { frame ->
                val decoded = frame.flatMap(::decodeSessionWireEvent)
                val outgoing = synchronized(lock) {
                    if (closing) return@synchronized null
                    when (decoded) {
                        is Result.Failure -> { stop(decoded.error); null }
                        is Result.Success -> receive(decoded.value)
                    }
                }
                if (outgoing != null) received.send(outgoing)
            }
            synchronized(lock) { stop("The agent session stopped.") }
        } catch (cancelled: CancellationException) {
            synchronized(lock) { if (!closing) stop(cancelled.message ?: "The session was cancelled.") }
            throw cancelled
        } catch (error: Exception) {
            synchronized(lock) { stop(error.message ?: "Could not start the session.") }
        } finally {
            if (acquired != null) withContext(NonCancellable) {
                val result = try {
                    host.closeSession(acquired)
                    withTimeoutOrNull(5_000) { host.awaitClosed(acquired) }
                        ?: Result.Failure("Closing the agent session timed out.")
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Result.Failure(error.message ?: "Could not close the agent session.")
                }
                synchronized(lock) { closure = result }
            }
        }
    }

    fun prompt(prompt: ChatPrompt): Result<Unit, String> = synchronized(lock) {
        enqueue("prompt") { encodeSessionCommand(it, "prompt", message = prompt.text, images = prompt.images) }
    }

    fun steer(prompt: ChatPrompt): Result<Unit, String> = synchronized(lock) {
        enqueue("steer") { encodeSessionCommand(it, "steer", message = prompt.text, images = prompt.images) }
    }

    fun loadHistory(cursor: String): Result<Unit, String> = synchronized(lock) {
        enqueue("load_history", "The chat history request timed out.") { encodeSessionCommand(it, "load_history", before = cursor) }
    }

    fun stop(): Result<Unit, String> = synchronized(lock) {
        enqueue("abort", "The chat control request timed out.") { encodeSessionCommand(it, "abort") }
    }

    fun clear(): Result<Unit, String> = synchronized(lock) {
        enqueue("clear", "The chat control request timed out.") { encodeSessionCommand(it, "clear") }
    }

    private fun enqueue(type: String, timeout: String? = null, build: (String) -> JsonObject): Result<Unit, String> {
        val active = session ?: return Result.Failure("The session is closed.")
        val id = (++sequence).toString()
        val expected = PendingRequest(type)
        pending[id] = expected
        if (timeout != null) expected.deadline = scope.launch {
            delay(60_000)
            synchronized(lock) { if (pending[id] === expected) stop(timeout) }
        }
        host.send(active, build(id)).getOrElse {
            pending.remove(id)?.deadline?.cancel()
            return Result.Failure(it)
        }
        if (closing) return Result.Failure("The session is closed.")
        return Result.Success(Unit)
    }

    private fun receive(event: DecodedWireEvent): PiSessionEvent? = when (event) {
        DecodedWireEvent.Ignored -> null
        is DecodedWireEvent.Fatal -> { stop(event.error); null }
        is DecodedWireEvent.Snapshot -> {
            startupDeadline?.cancel()
            startupDeadline = null
            PiSessionEvent.Snapshot(event.snapshot, event.error)
        }
        is DecodedWireEvent.Response -> {
            if (pending[event.id]?.command != event.command) null
            else {
                pending.remove(event.id)?.deadline?.cancel()
                if (event.success && event.command in setOf("abort", "clear")) {
                    pending.values.removeAll { req ->
                        (req.command in setOf("prompt", "steer", "load_history")).also { if (it) req.deadline?.cancel() }
                    }
                }
                when (event.command) {
                    "prompt" -> PiSessionEvent.PromptReply(event.success, event.error)
                    "steer" -> PiSessionEvent.SteerReply(event.success, event.error)
                    "load_history" -> PiSessionEvent.HistoryReply(event.success, event.error)
                    "abort" -> PiSessionEvent.StopReply(event.success, event.error)
                    "clear" -> PiSessionEvent.ClearReply(event.success, event.error)
                    else -> null
                }
            }
        }
    }

    private fun stop(error: String?) {
        if (closing) return
        closing = true
        val active = session
        session = null
        startupDeadline?.cancel()
        startupDeadline = null
        pending.values.forEach { it.deadline?.cancel() }
        pending.clear()
        failure = error
        received.close()
        active?.let(host::closeSession)
        run?.cancel()
    }

    fun close() {
        synchronized(lock) { stop(null) }
    }

    suspend fun awaitClosed(): Result<Unit, String> {
        val active = synchronized(lock) { run }
        active?.join()
        scope.cancel()
        return synchronized(lock) { closure }
    }
}
