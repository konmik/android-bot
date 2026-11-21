package com.zoffl.mybot.gateway.runtime

import com.zoffl.mybot.gateway.settings.ProviderEvent
import com.zoffl.mybot.gateway.settings.ProviderCommand
import com.zoffl.mybot.gateway.settings.decodeProviderEvent
import com.zoffl.mybot.gateway.settings.encodeProviderCommand
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import java.io.File
import java.util.UUID
import java.util.WeakHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class AgentWorkerId(val value: String)

private enum class WorkerPhase { Running, Closing, Releasing }
private enum class WorkerSignal { Close, Exit, Deadline }
private enum class WorkerAction { SendClose, ReleaseDevice, StopHost }

private data class WorkerTransition(val phase: WorkerPhase, val action: WorkerAction? = null)

private fun transition(phase: WorkerPhase, signal: WorkerSignal): WorkerTransition = when {
    signal == WorkerSignal.Exit && phase != WorkerPhase.Releasing -> WorkerTransition(WorkerPhase.Releasing, WorkerAction.ReleaseDevice)
    signal == WorkerSignal.Close && phase == WorkerPhase.Running -> WorkerTransition(WorkerPhase.Closing, WorkerAction.SendClose)
    signal == WorkerSignal.Deadline && phase == WorkerPhase.Closing -> WorkerTransition(phase, WorkerAction.StopHost)
    else -> WorkerTransition(phase)
}

@Serializable
private data class HostEnvelope(val sessionId: String, val event: JsonObject)

class AgentHostGateway(
    private val processes: LinuxProcesses,
    private val storage: AgentStorage,
    private val device: AndroidDeviceControl,
    private val dispatcher: CoroutineDispatcher,
) {
    private class Host(val process: LinuxProcessId, dispatcher: CoroutineDispatcher) {
        val pumps = CoroutineScope(SupervisorJob() + dispatcher)
        val commands = Channel<JsonObject>(Channel.UNLIMITED)
        var queued = 0
        var diagnostics = ""
        var stopping: CompletableDeferred<Result<Unit, String>>? = null
        var failure: String? = null
    }

    private class Worker(val host: Host, val session: String, val owner: String, val settings: Boolean) {
        val events = Channel<JsonObject>(64)
        val closed = CompletableDeferred<Result<Unit, String>>()
        var phase = WorkerPhase.Running
        var deadline: Job? = null
        var failure: String? = null
    }

    private sealed interface Open {
        data class Admitted(val id: AgentWorkerId) : Open
        data class Waiting(val worker: Worker) : Open
    }

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val lock = Any()
    private val reservations = mutableMapOf<String, Worker>()
    private val workers = WeakHashMap<AgentWorkerId, Worker>()
    private val retentions = mutableSetOf<String>()
    private var current: Host? = null
    private var starting: CompletableDeferred<Result<Unit, String>>? = null

    suspend fun retain(): Result<String, String> = admit {
        val token = UUID.randomUUID().toString()
        retentions.add(token)
        Result.Success(token)
    }

    fun release(token: String) {
        synchronized(lock) {
            if (retentions.remove(token)) current?.let(::stopIfIdle)
        }
    }

    suspend fun open(
        sessionId: String,
        cwd: String,
        owner: String,
        settings: Boolean = false,
        directory: File? = null,
    ): Result<AgentWorkerId, String> {
        val policy = device.displayPolicy(owner).getOrElse { return Result.Failure(it.message) }
        withContext(dispatcher) { storage.prepareWorker(sessionId, directory) }.getOrElse { return Result.Failure(it) }
        val command = buildJsonObject {
            put("type", "open")
            put("sessionId", sessionId)
            put("cwd", cwd)
            put("settings", settings)
            put("deviceOwner", owner)
            put("displayPolicy", policy.name)
        }
        while (true) {
            val booking = admit { host ->
                val previous = reservations[sessionId]
                when {
                    previous != null && previous.phase == WorkerPhase.Running && previous.host.stopping == null ->
                        Result.Failure("The conversation is already open.")
                    previous != null -> Result.Success(Open.Waiting(previous))
                    else -> {
                        val id = AgentWorkerId(UUID.randomUUID().toString())
                        val worker = Worker(host, sessionId, owner, settings)
                        reservations[sessionId] = worker
                        workers[id] = worker
                        if (enqueue(host, command)) Result.Success(Open.Admitted(id))
                        else {
                            reservations.remove(sessionId)
                            workers.remove(id)
                            Result.Failure("The agent host command queue is full.")
                        }
                    }
                }
            }.getOrElse { return Result.Failure(it) }
            when (booking) {
                is Open.Admitted -> return Result.Success(booking.id)
                is Open.Waiting -> {
                    val released = booking.worker.closed.await()
                    if (released is Result.Failure && synchronized(lock) { reservations[sessionId] === booking.worker }) return released
                }
            }
        }
    }

    fun sendConversation(id: AgentWorkerId, command: SessionCommand): Result<Unit, String> =
        send(id, appJson.encodeToJsonElement(SessionCommand.serializer(), command) as JsonObject, settings = false)

    fun sendProvider(id: AgentWorkerId, command: ProviderCommand): Result<Unit, String> =
        send(id, encodeProviderCommand(command), settings = true)

    private fun send(id: AgentWorkerId, command: JsonObject, settings: Boolean): Result<Unit, String> = synchronized(lock) {
        val worker = workers[id]
        if (worker == null || worker.settings != settings || worker.phase != WorkerPhase.Running || worker.host.stopping != null) {
            return Result.Failure("The session is closed.")
        }
        val queued = enqueue(worker.host, buildJsonObject {
            put("type", "command")
            put("sessionId", worker.session)
            put("command", command)
        })
        if (queued) Result.Success(Unit) else Result.Failure("The agent host command queue is full.")
    }

    private fun enqueue(host: Host, command: JsonObject, closingWorker: Boolean = false): Boolean {
        if (!closingWorker && host.queued >= 64) return false
        host.queued++
        if (host.commands.trySend(command).isSuccess) return true
        host.queued--
        return false
    }

    fun conversationEvents(id: AgentWorkerId): Flow<Result<SessionEvent, String>> = events(id, false).map {
        when (it) {
            is Result.Failure -> it
            is Result.Success -> decodeSessionEvent(it.value)
        }
    }

    fun providerEvents(id: AgentWorkerId): Flow<Result<ProviderEvent, String>> = events(id, true).mapNotNull { frame ->
        when (frame) {
            is Result.Failure -> frame
            is Result.Success -> when (val event = decodeProviderEvent(frame.value)) {
                is Result.Failure -> event
                is Result.Success -> event.value?.let { Result.Success(it) }
            }
        }
    }

    private fun events(id: AgentWorkerId, settings: Boolean): Flow<Result<JsonObject, String>> {
        val worker = synchronized(lock) { workers[id]?.takeIf { it.settings == settings } }
            ?: return flowOf(Result.Failure("The session is closed."))
        return flow {
            for (event in worker.events) emit(Result.Success(event))
            synchronized(lock) { worker.failure }?.let { emit(Result.Failure(it)) }
        }
    }

    fun close(id: AgentWorkerId) {
        synchronized(lock) { workers[id]?.let { dispatch(it, WorkerSignal.Close) } }
    }

    suspend fun awaitClosed(id: AgentWorkerId): Result<Unit, String> =
        synchronized(lock) { workers[id]?.closed }?.await() ?: Result.Failure("Unknown worker.")

    private suspend fun <T> admit(book: (Host) -> Result<T, String>): Result<T, String> {
        while (true) {
            var launch = false
            val pending = synchronized(lock) {
                val host = current
                if (host != null) {
                    val stopped = host.stopping ?: return book(host)
                    if (stopped.isCompleted) releaseProcess(host) else stopped
                } else starting ?: CompletableDeferred<Result<Unit, String>>().also {
                    launch = true
                    starting = it
                }
            }
            if (launch) return withContext(NonCancellable) {
                val process = try {
                    processes.openHost()
                } catch (cancelled: CancellationException) {
                    synchronized(lock) {
                        starting = null
                        pending.complete(Result.Failure("The agent host startup was cancelled."))
                    }
                    throw cancelled
                } catch (error: Exception) {
                    Result.Failure(error.message ?: "Could not start the agent host.")
                }
                synchronized(lock) {
                    starting = null
                    when (process) {
                        is Result.Failure -> {
                            pending.complete(process)
                            process
                        }
                        is Result.Success -> {
                            val host = Host(process.value, dispatcher)
                            current = host
                            val result = book(host)
                            startPumps(host)
                            stopIfIdle(host)
                            pending.complete(Result.Success(Unit))
                            result
                        }
                    }
                }
            }
            pending.await().getOrElse { return Result.Failure(it) }
        }
    }

    private fun startPumps(host: Host) {
        host.pumps.launch {
            for (command in host.commands) {
                synchronized(lock) { host.queued-- }
                processes.send(host.process, command.toString() + "\n").getOrElse {
                    synchronized(lock) { stopHost(host, it) }
                    return@launch
                }
            }
        }
        host.pumps.launch {
            while (true) {
                val chunk = processes.nextDiagnostic(host.process).getOrElse {
                    synchronized(lock) { stopHost(host, it) }
                    return@launch
                } ?: return@launch
                synchronized(lock) { host.diagnostics = (host.diagnostics + chunk).takeLast(16_384) }
            }
        }
        host.pumps.launch {
            while (true) {
                val line = processes.nextLine(host.process).getOrElse {
                    synchronized(lock) { stopHost(host, it) }
                    return@launch
                }
                if (line == null) {
                    synchronized(lock) { stopHost(host, "The agent host stopped.") }
                    return@launch
                }
                val frame = captureResult("Invalid agent host response.") { appJson.decodeFromString<HostEnvelope>(line) }
                    .getOrElse {
                        synchronized(lock) { stopHost(host, it) }
                        return@launch
                    }
                synchronized(lock) {
                    val worker = reservations[frame.sessionId]
                    if (worker != null && worker.host === host && host.stopping == null) receive(worker, frame.event)
                }
            }
        }
    }

    private fun receive(worker: Worker, event: JsonObject) {
        if (worker.phase == WorkerPhase.Releasing) return
        when ((event["type"] as? JsonPrimitive)?.content) {
            "ready" -> Unit
            "closed" -> dispatch(worker, WorkerSignal.Exit)
            "fatal" -> {
                val message = (event["error"] as? JsonPrimitive)?.content
                    ?: if (worker.settings) "Provider settings stopped." else "The agent session stopped."
                reportFailure(worker, message)
                dispatch(worker, WorkerSignal.Close)
            }
            else -> if (worker.phase == WorkerPhase.Running && worker.events.trySend(event).isFailure) {
                reportFailure(worker, "The worker event queue is full.")
                dispatch(worker, WorkerSignal.Close)
            }
        }
    }

    private fun reportFailure(worker: Worker, message: String) {
        if (worker.failure != null) return
        worker.failure = message
        worker.events.close()
    }

    private fun dispatch(worker: Worker, signal: WorkerSignal) {
        val next = transition(worker.phase, signal)
        worker.phase = next.phase
        when (next.action) {
            WorkerAction.SendClose -> if (worker.host.stopping == null) {
                worker.deadline = scope.launch {
                    delay(10_000)
                    synchronized(lock) { dispatch(worker, WorkerSignal.Deadline) }
                }
                val command = buildJsonObject { put("type", "close"); put("sessionId", worker.session) }
                if (!enqueue(worker.host, command, closingWorker = true)) stopHost(worker.host, "Could not close the worker.")
            }
            WorkerAction.ReleaseDevice -> {
                worker.deadline?.cancel()
                worker.events.close()
                val hostFailure = worker.host.failure
                scope.launch {
                    val released = captureResult("Could not release device control.") { device.unregister(worker.owner).join() }
                    synchronized(lock) {
                        if (released is Result.Success) reservations.remove(worker.session, worker)
                        worker.closed.complete(hostFailure?.let { Result.Failure(it) } ?: released)
                        stopIfIdle(worker.host)
                    }
                }
            }
            WorkerAction.StopHost -> stopHost(worker.host, "The agent worker did not exit in time.")
            null -> Unit
        }
    }

    private fun stopIfIdle(host: Host) {
        if (retentions.isEmpty() && reservations.values.none { it.host === host && it.phase != WorkerPhase.Releasing }) stopHost(host, null)
    }

    private fun stopHost(host: Host, message: String?) {
        if (current !== host || host.stopping != null) return
        val stopped = CompletableDeferred<Result<Unit, String>>()
        host.stopping = stopped
        host.failure = message?.let { if (host.diagnostics.isBlank()) it else "$it\n${host.diagnostics.trim()}" }
        host.failure?.let { error ->
            reservations.values.filter { it.host === host && it.phase != WorkerPhase.Releasing }.forEach {
                reportFailure(it, error)
            }
        }
        host.commands.cancel()
        host.pumps.cancel()
        releaseProcess(host, stopped)
    }

    private fun releaseProcess(
        host: Host,
        stopped: CompletableDeferred<Result<Unit, String>> = CompletableDeferred(),
    ): CompletableDeferred<Result<Unit, String>> {
        host.stopping = stopped
        scope.launch {
            val released = processes.release(host.process)
            synchronized(lock) {
                val workers = reservations.values.filter { it.host === host && it.phase != WorkerPhase.Releasing }
                when (released) {
                    is Result.Success -> {
                        current = null
                        workers.forEach { dispatch(it, WorkerSignal.Exit) }
                        if (host.failure != null && retentions.isNotEmpty()) recoverRetention()
                    }
                    is Result.Failure -> workers.forEach { it.closed.complete(released) }
                }
                stopped.complete(released)
            }
        }
        return stopped
    }

    private fun recoverRetention() {
        scope.launch {
            var backoff = 1_000L
            while (true) {
                delay(backoff)
                if (synchronized(lock) { retentions.isEmpty() || current != null }) return@launch
                if (admit { Result.Success(Unit) } is Result.Success) return@launch
                backoff = (backoff * 2).coerceAtMost(30_000L)
            }
        }
    }
}
