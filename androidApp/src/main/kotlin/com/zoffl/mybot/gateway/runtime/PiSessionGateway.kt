package com.zoffl.mybot.gateway.runtime

import com.zoffl.mybot.stateful.chat.ChatControl
import com.zoffl.mybot.stateful.chat.ChatPrompt
import com.zoffl.mybot.util.Result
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

sealed interface SessionWorkerClosure {
    data object NotOpened : SessionWorkerClosure
    data class Closed(val result: Result<Unit, String>) : SessionWorkerClosure
}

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
    private var worker: AgentWorkerId? = null
    private var run: Job? = null
    private var startupDeadline: Job? = null
    private var closing = false
    private var closure: SessionWorkerClosure = SessionWorkerClosure.NotOpened

    fun start(directory: File?, savedId: String, cwd: String, owner: String) {
        synchronized(lock) {
            if (closing || run != null) return
            val job = scope.launch(start = CoroutineStart.LAZY) { serve(directory, savedId, cwd, owner) }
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

    private suspend fun serve(directory: File?, savedId: String, cwd: String, owner: String) {
        var acquired: AgentWorkerId? = null
        try {
            val opened = host.open(savedId, cwd, owner, directory = directory).getOrElse {
                synchronized(lock) { stop(it) }
                return
            }
            acquired = opened
            synchronized(lock) {
                if (closing) return
                worker = opened
                for (command in listOf("get_state", "get_messages")) {
                    enqueue { SessionCommand(it, command) }.getOrElse { stop(it); return }
                }
            }
            host.conversationEvents(opened).collect { frame ->
                synchronized(lock) {
                    if (!closing) when (frame) {
                        is Result.Failure -> stop(frame.error)
                        is Result.Success -> receive(frame.value)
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
                synchronized(lock) { closure = SessionWorkerClosure.Closed(result) }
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
        val active = worker ?: return Result.Failure("The session is closed.")
        val request = command((++sequence).toString())
        val expected = Request(request.type)
        pending[request.id] = expected
        if (timeout != null) expected.deadline = scope.launch {
            delay(60_000)
            synchronized(lock) { if (pending[request.id] === expected) stop(timeout) }
        }
        host.sendConversation(active, request).getOrElse {
            pending.remove(request.id)?.deadline?.cancel()
            return Result.Failure(it)
        }
        if (closing) return Result.Failure("The session is closed.")
        return Result.Success(request.id)
    }

    private fun receive(event: SessionEvent) {
        if (event.type == "response") {
            if (pending[event.id]?.command != event.command) return
            pending.remove(event.id)?.deadline?.cancel()
            when (event.command) {
                "get_messages" -> {
                    startupDeadline?.cancel()
                    startupDeadline = null
                    pending.entries.removeAll { it.value.command == "get_state" }
                }
                "abort", "clear" -> {
                    if (event.success) pending.values.removeAll { request ->
                        (request.command in setOf("prompt", "steer", "load_history")).also { removed ->
                            if (removed) request.deadline?.cancel()
                        }
                    }
                }
            }
        }
        if (received.trySend(event).isFailure) stop("The conversation event queue is full.")
    }

    private fun stop(error: String?) {
        if (closing) return
        closing = true
        worker = null
        pending.clear()
        failure = error
        received.close()
        scope.cancel()
    }

    fun close() {
        synchronized(lock) { stop(null) }
    }

    suspend fun awaitClosed(): SessionWorkerClosure {
        scope.coroutineContext.job.join()
        return synchronized(lock) { closure }
    }
}
