package com.zoffl.android.bot.gateway.runtime

import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.flatMap
import kotlin.time.Duration.Companion.seconds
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

    fun open(savedId: String, cwd: String, owner: String, displayPolicy: DisplayPolicy): Flow<PiSessionEvent> = flow {
        val active = synchronized(lock) {
            if (closing || started) return@flow
            started = true
            val job = scope.launch(start = CoroutineStart.LAZY) { serve(savedId, cwd, owner, displayPolicy) }
            run = job
            startupDeadline = scope.launch {
                delay(60.seconds)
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

    private suspend fun serve(savedId: String, cwd: String, owner: String, displayPolicy: DisplayPolicy) {
        var acquired: HostSessionKey? = null
        try {
            val opened = host.openSession(savedId, cwd, owner, displayPolicy)
            if (opened is Result.Failure) {
                synchronized(lock) { stop(opened.error) }
                return
            }
            val key = (opened as Result.Success).value
            acquired = key
            if (!installOpenedSession(key)) return
            collectSessionEvents(key)
            synchronized(lock) { stop("The agent session stopped.") }
        } catch (cancelled: CancellationException) {
            stopOnCancel(cancelled)
            throw cancelled
        } catch (error: Exception) {
            stopOnError(error)
        } finally {
            closeAcquiredSession(acquired)
        }
    }

    private fun installOpenedSession(opened: HostSessionKey): Boolean = synchronized(lock) {
        if (closing) return false
        session = opened
        true
    }

    private suspend fun collectSessionEvents(opened: HostSessionKey) {
        host.events(opened).collect { frame -> handleHostFrame(frame) }
    }

    private suspend fun handleHostFrame(frame: Result<String, String>) {
        val outgoing = processDecodedFrame(frame.flatMap(::decodeSessionHostEvent))
        if (outgoing != null) received.send(outgoing)
    }

    private fun processDecodedFrame(decoded: Result<DecodedWireEvent, String>): PiSessionEvent? = synchronized(lock) {
        if (closing) return null
        when (decoded) {
            is Result.Failure -> { stop(decoded.error); null }
            is Result.Success -> receive(decoded.value)
        }
    }

    private fun stopOnCancel(cancelled: CancellationException) {
        synchronized(lock) { if (!closing) stop(cancelled.message ?: "The session was cancelled.") }
    }

    private fun stopOnError(error: Exception) {
        synchronized(lock) { stop(error.message ?: "Could not start the session.") }
    }

    private suspend fun closeAcquiredSession(acquired: HostSessionKey?) {
        if (acquired == null) return
        withContext(NonCancellable) { recordSessionClosure(acquired) }
    }

    private suspend fun recordSessionClosure(acquired: HostSessionKey) {
        val result = try {
            closeSessionWithTimeout(acquired)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.Failure(closureErrorMessage(error))
        }
        synchronized(lock) { closure = result }
    }

    private suspend fun closeSessionWithTimeout(acquired: HostSessionKey): Result<Unit, String> {
        host.closeSession(acquired)
        return withTimeoutOrNull(5.seconds) { host.awaitClosed(acquired) }
            ?: Result.Failure("Closing the agent session timed out.")
    }

    private fun closureErrorMessage(error: Exception): String =
        error.message ?: "Could not close the agent session."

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

    private fun enqueue(type: String, timeout: String? = null, build: (String) -> HostCommand<*>): Result<Unit, String> {
        val active = session ?: return Result.Failure("The session is closed.")
        val id = (++sequence).toString()
        val expected = PendingRequest(type)
        pending[id] = expected
        scheduleRequestDeadline(id, expected, timeout)
        return sendEnqueuedCommand(active, id, build(id))
    }

    private fun scheduleRequestDeadline(id: String, expected: PendingRequest, timeout: String?) {
        if (timeout == null) return
        expected.deadline = scope.launch {
            delay(60.seconds)
            expirePendingRequest(id, expected, timeout)
        }
    }

    private fun expirePendingRequest(id: String, expected: PendingRequest, timeout: String) {
        synchronized(lock) {
            if (pending[id] === expected) stop(timeout)
        }
    }

    private fun sendEnqueuedCommand(active: HostSessionKey, id: String, command: HostCommand<*>): Result<Unit, String> =
        when (val sent = host.send(active, command)) {
            is Result.Failure -> {
                clearPendingRequest(id)
                sent
            }
            is Result.Success -> checkNotClosing()
        }

    private fun checkNotClosing(): Result<Unit, String> =
        if (closing) Result.Failure("The session is closed.") else Result.Success(Unit)

    private fun receive(event: DecodedWireEvent): PiSessionEvent? = when (event) {
        DecodedWireEvent.Ignored -> null
        is DecodedWireEvent.Fatal -> receiveFatal(event)
        is DecodedWireEvent.Snapshot -> receiveSnapshot(event)
        is DecodedWireEvent.Response -> receiveResponse(event)
    }

    private fun receiveFatal(event: DecodedWireEvent.Fatal): PiSessionEvent? {
        stop(event.error)
        return null
    }

    private fun receiveSnapshot(event: DecodedWireEvent.Snapshot): PiSessionEvent {
        startupDeadline?.cancel()
        startupDeadline = null
        return PiSessionEvent.Snapshot(event.snapshot, event.error)
    }

    private fun receiveResponse(event: DecodedWireEvent.Response): PiSessionEvent? {
        if (!matchesPendingCommand(event.id, event.command)) return null
        clearPendingRequest(event.id)
        maybeCancelTurnRequests(event)
        return replyFactories[event.command]?.invoke(event.success, event.error)
    }

    private fun matchesPendingCommand(id: String, command: String): Boolean {
        val request = pending[id] ?: return false
        return request.command == command
    }

    private fun clearPendingRequest(id: String) {
        pending.remove(id)?.deadline?.cancel()
    }

    private fun maybeCancelTurnRequests(event: DecodedWireEvent.Response) {
        if (event.success && event.command in CONTROL_COMMANDS) {
            pending.values.removeAll(::cancelIfTurnRequest)
        }
    }

    private fun cancelIfTurnRequest(request: PendingRequest): Boolean {
        if (request.command !in TURN_COMMANDS) return false
        request.deadline?.cancel()
        return true
    }

    private fun stop(error: String?) {
        if (closing) return
        closing = true
        val active = session
        session = null
        cancelStartupDeadline()
        cancelAllPendingRequests()
        failure = error
        received.close()
        closeHostSession(active)
        cancelRunJob()
    }

    private fun cancelStartupDeadline() {
        startupDeadline?.cancel()
        startupDeadline = null
    }

    private fun cancelAllPendingRequests() {
        for (request in pending.values) {
            cancelRequestDeadline(request)
        }
        pending.clear()
    }

    private fun cancelRequestDeadline(request: PendingRequest) {
        request.deadline?.cancel()
    }

    private fun closeHostSession(active: HostSessionKey?) {
        active?.let(host::closeSession)
    }

    private fun cancelRunJob() {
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

    private val replyFactories: Map<String, (Boolean, String?) -> PiSessionEvent> = mapOf(
        "prompt" to { ok, err -> PiSessionEvent.PromptReply(ok, err) },
        "steer" to { ok, err -> PiSessionEvent.SteerReply(ok, err) },
        "load_history" to { ok, err -> PiSessionEvent.HistoryReply(ok, err) },
        "abort" to { ok, err -> PiSessionEvent.StopReply(ok, err) },
        "clear" to { ok, err -> PiSessionEvent.ClearReply(ok, err) },
    )

    private companion object {
        val CONTROL_COMMANDS = setOf("abort", "clear")
        val TURN_COMMANDS = setOf("prompt", "steer", "load_history")
    }
}
