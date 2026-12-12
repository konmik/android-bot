package com.zoffl.mybot.gateway.runtime

import com.zoffl.mybot.gateway.device.DisplayPolicy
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class AgentSessionId(val value: String)

private enum class SessionPhase { Running, Closing, Closed }

@Serializable
private data class HostEnvelope(val sessionId: String, val event: JsonObject)

class AgentHostGateway(
    private val processes: LinuxProcesses,
    private val storage: AgentStorage,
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

    private class Session(val host: Host, val sessionId: String, val settings: Boolean) {
        val events = Channel<JsonObject>(64)
        val closed = CompletableDeferred<Result<Unit, String>>()
        var phase = SessionPhase.Running
        var deadline: Job? = null
        var failure: String? = null
    }

    private sealed interface Open {
        data class Admitted(val id: AgentSessionId) : Open
        data class Waiting(val session: Session) : Open
    }

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val lock = Any()
    private val reservations = mutableMapOf<String, Session>()
    private val sessions = WeakHashMap<AgentSessionId, Session>()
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
        displayPolicy: DisplayPolicy,
        settings: Boolean = false,
        directory: File? = null,
    ): Result<AgentSessionId, String> {
        withContext(dispatcher) { storage.prepareSession(sessionId, directory) }.getOrElse { return Result.Failure(it) }
        val command = buildJsonObject {
            put("type", "open")
            put("sessionId", sessionId)
            put("cwd", cwd)
            put("settings", settings)
            put("deviceOwner", owner)
            put("displayPolicy", displayPolicy.name)
        }
        while (true) {
            val booking = admit { host ->
                val previous = reservations[sessionId]
                when {
                    previous != null && previous.phase == SessionPhase.Running && previous.host.stopping == null ->
                        Result.Failure("The conversation is already open.")
                    previous != null -> Result.Success(Open.Waiting(previous))
                    else -> {
                        if (!enqueue(host, command)) Result.Failure("The agent host command queue is full.")
                        else {
                            val id = AgentSessionId(UUID.randomUUID().toString())
                            val session = Session(host, sessionId, settings)
                            reservations[sessionId] = session
                            sessions[id] = session
                            Result.Success(Open.Admitted(id))
                        }
                    }
                }
            }.getOrElse { return Result.Failure(it) }
            when (booking) {
                is Open.Admitted -> return Result.Success(booking.id)
                is Open.Waiting -> {
                    val released = booking.session.closed.await()
                    if (released is Result.Failure && synchronized(lock) { reservations[sessionId] === booking.session }) return released
                }
            }
        }
    }

    fun send(id: AgentSessionId, command: JsonObject): Result<Unit, String> = synchronized(lock) {
        val session = sessions[id]
        if (session == null || session.phase != SessionPhase.Running || session.host.stopping != null) {
            return Result.Failure("The session is closed.")
        }
        val queued = enqueue(session.host, buildJsonObject {
            put("type", "command")
            put("sessionId", session.sessionId)
            put("command", command)
        })
        if (queued) Result.Success(Unit) else Result.Failure("The agent host command queue is full.")
    }

    private fun enqueue(host: Host, command: JsonObject, closingSession: Boolean = false): Boolean {
        if (!closingSession && host.queued >= 64) return false
        host.queued++
        if (host.commands.trySend(command).isSuccess) return true
        host.queued--
        return false
    }

    fun events(id: AgentSessionId): Flow<Result<JsonObject, String>> {
        val session = synchronized(lock) { sessions[id] }
            ?: return flowOf(Result.Failure("The session is closed."))
        return flow {
            for (event in session.events) emit(Result.Success(event))
            synchronized(lock) { session.failure }?.let { emit(Result.Failure(it)) }
        }
    }

    fun close(id: AgentSessionId) {
        synchronized(lock) { sessions[id]?.let(::beginClose) }
    }

    suspend fun awaitClosed(id: AgentSessionId): Result<Unit, String> =
        synchronized(lock) { sessions[id]?.closed }?.await() ?: Result.Failure("Unknown session.")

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
                    val session = reservations[frame.sessionId]
                    if (session != null && session.host === host && host.stopping == null) receive(session, frame.event)
                }
            }
        }
    }

    private fun receive(session: Session, event: JsonObject) {
        if (session.phase == SessionPhase.Closed) return
        when ((event["type"] as? JsonPrimitive)?.content) {
            "ready" -> Unit
            "closed" -> completeClose(session)
            "fatal" -> {
                val message = (event["error"] as? JsonPrimitive)?.content
                    ?: if (session.settings) "Provider settings stopped." else "The agent session stopped."
                reportFailure(session, message)
                beginClose(session)
            }
            else -> if (session.phase == SessionPhase.Running && session.events.trySend(event).isFailure) {
                reportFailure(session, "The session event queue is full.")
                beginClose(session)
            }
        }
    }

    private fun reportFailure(session: Session, message: String) {
        if (session.failure != null) return
        session.failure = message
        session.events.close()
    }

    private fun beginClose(session: Session) {
        if (session.phase != SessionPhase.Running) return
        session.phase = SessionPhase.Closing
        if (session.host.stopping != null) return
        session.deadline = scope.launch {
            delay(10_000)
            synchronized(lock) {
                if (session.phase == SessionPhase.Closing) stopHost(session.host, "The agent session did not close in time.")
            }
        }
        val command = buildJsonObject { put("type", "close"); put("sessionId", session.sessionId) }
        if (!enqueue(session.host, command, closingSession = true)) stopHost(session.host, "Could not close the session.")
    }

    private fun completeClose(session: Session) {
        if (session.phase == SessionPhase.Closed) return
        session.phase = SessionPhase.Closed
        session.deadline?.cancel()
        session.events.close()
        reservations.remove(session.sessionId, session)
        session.closed.complete(session.host.failure?.let { Result.Failure(it) } ?: Result.Success(Unit))
        stopIfIdle(session.host)
    }

    private fun stopIfIdle(host: Host) {
        if (retentions.isEmpty() && reservations.values.none { it.host === host && it.phase != SessionPhase.Closed }) stopHost(host, null)
    }

    private fun stopHost(host: Host, message: String?) {
        if (current !== host || host.stopping != null) return
        val stopped = CompletableDeferred<Result<Unit, String>>()
        host.stopping = stopped
        host.failure = message?.let { if (host.diagnostics.isBlank()) it else "$it\n${host.diagnostics.trim()}" }
        host.failure?.let { error ->
            reservations.values.filter { it.host === host && it.phase != SessionPhase.Closed }.forEach {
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
                val active = reservations.values.filter { it.host === host && it.phase != SessionPhase.Closed }
                when (released) {
                    is Result.Success -> {
                        current = null
                        active.forEach(::completeClose)
                        if (host.failure != null && retentions.isNotEmpty()) recoverRetention()
                    }
                    is Result.Failure -> active.forEach { it.closed.complete(released) }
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
