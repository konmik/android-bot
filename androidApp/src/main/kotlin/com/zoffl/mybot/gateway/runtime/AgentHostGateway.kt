package com.zoffl.mybot.gateway.runtime

import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable

data class HostSessionKey(val value: Long)
data class HostRetentionId(val value: Long)

class HostCommand<T>(val serializer: KSerializer<T>, val value: T) {
    fun encodePayload(): String = appJson.encodeToString(serializer, value)

    fun encodeEnvelope(sessionId: String): String = appJson.encodeToString(
        WireHostCommandEnvelope.serializer(serializer),
        WireHostCommandEnvelope(sessionId = sessionId, command = value),
    )
}

@Serializable
data class WireHostEventEnvelope<T>(val sessionId: String = "", val event: T)

@Serializable
private data class WireHostEventHeader(val type: String? = null, val error: String? = null)

@Serializable
private data class WireHostOpenCommand(
    val type: String = "open",
    val sessionId: String,
    val cwd: String,
    val settings: Boolean,
    val deviceOwner: String,
    val displayPolicy: String,
)

@Serializable
private data class WireHostCloseCommand(
    val type: String = "close",
    val sessionId: String,
)

@Serializable
private data class WireHostCommandEnvelope<T>(
    val type: String = "command",
    val sessionId: String,
    val command: T,
)

private enum class SessionPhase { Running, Closing, Closed }

class AgentHostGateway(
    private val processes: LinuxProcesses,
    private val storage: AgentStorage,
    private val dispatchers: AppDispatchers,
) {
    private class Host(val process: LinuxProcessId, dispatcher: CoroutineDispatcher) {
        val pumps = CoroutineScope(Job() + dispatcher)
        val commands = Channel<String>(Channel.UNLIMITED)
        var queued = 0
        var diagnostics = ""
        var stopping = false
        var stopResult: Result<Unit, String>? = null
        var failure: String? = null
    }

    private class Session(val key: HostSessionKey, val host: Host, val sessionId: String, val settings: Boolean) {
        val events = Channel<String>(64)
        var collectorBound = false
        var closedAwaited = false
        var phase = SessionPhase.Running
        var closedResult: Result<Unit, String>? = null
        var deadline: Job? = null
        var failure: String? = null
    }

    private sealed interface Open {
        class Admitted(val key: HostSessionKey) : Open
        class Waiting(val session: Session) : Open
    }

    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val lock = Any()
    private val nextKey = AtomicLong(0L)
    private val nextRetention = AtomicLong(0L)
    private val signal = MutableStateFlow(0L)
    private val reservations = mutableMapOf<String, Session>()
    private val sessions = mutableMapOf<HostSessionKey, Session>()
    private val retentions = mutableSetOf<HostRetentionId>()
    private var current: Host? = null
    private var startingId = 0L
    private var startupInFlight = false
    private var lastStartupResult: Result<Unit, String>? = null

    private fun notifyStateLocked() { signal.value += 1L }

    suspend fun retain(): Result<HostRetentionId, String> = admit {
        val token = HostRetentionId(nextRetention.incrementAndGet())
        retentions.add(token)
        Result.Success(token)
    }

    fun release(token: HostRetentionId) {
        synchronized(lock) {
            if (retentions.remove(token)) current?.let(::stopIfIdle)
        }
    }

    suspend fun openSession(
        sessionId: String,
        cwd: String,
        owner: String,
        displayPolicy: DisplayPolicy,
        settings: Boolean = false,
    ): Result<HostSessionKey, String> {
        storage.prepareSession(sessionId, cwd).getOrElse { return Result.Failure(it) }
        val command = appJson.encodeToString(
            WireHostOpenCommand(
                sessionId = sessionId,
                cwd = cwd,
                settings = settings,
                deviceOwner = owner,
                displayPolicy = displayPolicy.name,
            ),
        )
        while (true) {
            val booking = admit { host ->
                val previous = reservations[sessionId]
                when {
                    previous != null && previous.phase == SessionPhase.Running && !previous.host.stopping ->
                        Result.Failure("The conversation is already open.")
                    previous != null -> Result.Success(Open.Waiting(previous))
                    else -> {
                        if (!enqueue(host, command)) Result.Failure("The agent host command queue is full.")
                        else {
                            val key = HostSessionKey(nextKey.incrementAndGet())
                            val session = Session(key, host, sessionId, settings)
                            reservations[sessionId] = session
                            sessions[key] = session
                            Result.Success(Open.Admitted(key))
                        }
                    }
                }
            }.getOrElse { return Result.Failure(it) }
            when (booking) {
                is Open.Admitted -> return Result.Success(booking.key)
                is Open.Waiting -> {
                    signal.first { synchronized(lock) { booking.session.closedResult != null } }
                    val released = synchronized(lock) { booking.session.closedResult!! }
                    if (released is Result.Failure && synchronized(lock) { reservations[sessionId] === booking.session }) return released
                }
            }
        }
    }

    fun send(key: HostSessionKey, command: HostCommand<*>): Result<Unit, String> = synchronized(lock) {
        val session = sessions[key]
        if (session == null || session.phase != SessionPhase.Running || session.host.stopping) {
            return Result.Failure("The session is closed.")
        }
        val queued = enqueue(session.host, command.encodeEnvelope(session.sessionId))
        if (queued) Result.Success(Unit) else Result.Failure("The agent host command queue is full.")
    }

    private fun enqueue(host: Host, command: String, closingSession: Boolean = false): Boolean {
        if (!closingSession && host.queued >= 64) return false
        host.queued++
        if (host.commands.trySend(command).isSuccess) return true
        host.queued--
        return false
    }

    fun events(key: HostSessionKey): Flow<Result<String, String>> {
        val session = synchronized(lock) {
            val found = sessions[key] ?: return flowOf(Result.Failure("The session is closed."))
            if (found.collectorBound) return flowOf(Result.Failure("The session event stream is already collected."))
            found.collectorBound = true
            found
        }
        return flow {
            for (event in session.events) emit(Result.Success(event))
            val err = synchronized(lock) {
                if (session.phase == SessionPhase.Closed && session.closedAwaited) sessions.remove(key, session)
                session.failure
            }
            err?.let { emit(Result.Failure(it)) }
        }
    }

    fun closeSession(key: HostSessionKey) {
        synchronized(lock) { sessions[key]?.let(::beginClose) }
    }

    suspend fun awaitClosed(key: HostSessionKey): Result<Unit, String> {
        val session = synchronized(lock) { sessions[key] } ?: return Result.Failure("Unknown session.")
        signal.first { synchronized(lock) { session.closedResult != null } }
        return synchronized(lock) {
            val result = session.closedResult ?: Result.Failure("Unknown session.")
            session.closedAwaited = true
            if (session.phase == SessionPhase.Closed && session.collectorBound) sessions.remove(key, session)
            result
        }
    }

    private suspend fun <T> admit(book: (Host) -> Result<T, String>): Result<T, String> {
        while (true) {
            var launchId = 0L
            var waitHost: Host? = null
            var waitStartId = 0L
            synchronized(lock) {
                val host = current
                if (host != null) {
                    if (!host.stopping) return book(host)
                    if (host.stopResult != null) releaseProcessLocked(host)
                    waitHost = host
                } else if (!startupInFlight) {
                    startupInFlight = true
                    startingId += 1L
                    lastStartupResult = null
                    launchId = startingId
                    waitStartId = launchId
                } else {
                    waitStartId = startingId
                }
            }
            if (launchId != 0L) launchHost(launchId)
            val stoppingHost = waitHost
            if (stoppingHost != null) {
                signal.first { synchronized(lock) { current !== stoppingHost || stoppingHost.stopResult != null } }
                val res = synchronized(lock) { if (current === stoppingHost) stoppingHost.stopResult else Result.Success(Unit) }
                if (res is Result.Failure) return res
            } else {
                signal.first { synchronized(lock) { !startupInFlight || startingId != waitStartId } }
                val res = synchronized(lock) { if (startingId == waitStartId) lastStartupResult else null }
                if (res is Result.Failure) return res
            }
        }
    }

    private fun launchHost(id: Long) {
        scope.launch {
            val process = try {
                withTimeoutOrNull(30.seconds) { processes.openHost() } ?: Result.Failure("Could not start the agent host.")
            } catch (cancelled: CancellationException) {
                synchronized(lock) {
                    if (startingId == id && startupInFlight) {
                        startupInFlight = false
                        lastStartupResult = Result.Failure("The agent host startup was cancelled.")
                        notifyStateLocked()
                    }
                }
                throw cancelled
            } catch (error: Exception) {
                Result.Failure(error.message ?: "Could not start the agent host.")
            }
            synchronized(lock) {
                if (startingId == id && startupInFlight) {
                    startupInFlight = false
                    when (process) {
                        is Result.Failure -> lastStartupResult = process
                        is Result.Success -> {
                            val host = Host(process.value, dispatchers.io)
                            current = host
                            startPumps(host)
                            lastStartupResult = Result.Success(Unit)
                        }
                    }
                    notifyStateLocked()
                }
            }
        }
    }

    private fun startPumps(host: Host) {
        host.pumps.launch {
            var reason: String? = null
            try {
                for (command in host.commands) {
                    synchronized(lock) { host.queued-- }
                    processes.send(host.process, command + "\n").getOrElse { reason = it; return@launch }
                }
            } finally {
                if (reason != null) synchronized(lock) { stopHost(host, reason) }
            }
        }
        host.pumps.launch {
            var reason: String? = null
            try {
                while (true) {
                    val chunk = processes.nextDiagnostic(host.process).getOrElse { reason = it; return@launch } ?: return@launch
                    synchronized(lock) { host.diagnostics = (host.diagnostics + chunk).takeLast(16_384) }
                }
            } finally {
                if (reason != null) synchronized(lock) { stopHost(host, reason) }
            }
        }
        host.pumps.launch {
            var reason: String? = null
            try {
                while (true) {
                    val line = processes.nextLine(host.process).getOrElse { reason = it; return@launch }
                    if (line == null) { reason = "The agent host stopped."; return@launch }
                    val frame = captureResult("Invalid agent host response.") {
                        appJson.decodeFromString<WireHostEventEnvelope<WireHostEventHeader>>(line)
                    }.getOrElse { reason = it; return@launch }
                    if (frame.sessionId.isEmpty()) { reason = "Invalid agent host response."; return@launch }
                    synchronized(lock) {
                        val session = reservations[frame.sessionId]
                        if (session != null && session.host === host && !host.stopping) receive(session, frame.event, line)
                    }
                }
            } finally {
                synchronized(lock) { stopHost(host, reason ?: "The agent host stopped.") }
            }
        }
    }

    private fun receive(session: Session, header: WireHostEventHeader, line: String) {
        if (session.phase == SessionPhase.Closed) return
        when (header.type) {
            "ready" -> Unit
            "closed" -> completeClose(session)
            "fatal" -> {
                val message = header.error
                    ?: if (session.settings) "Provider settings stopped." else "The agent session stopped."
                reportFailure(session, message)
                beginClose(session)
            }
            else -> if (session.phase == SessionPhase.Running && session.events.trySend(line).isFailure) {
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
        if (session.host.stopping) return
        session.deadline = scope.launch {
            delay(10_000)
            synchronized(lock) {
                if (session.phase == SessionPhase.Closing) stopHost(session.host, "The agent session did not close in time.")
            }
        }
        val command = appJson.encodeToString(WireHostCloseCommand(sessionId = session.sessionId))
        if (!enqueue(session.host, command, closingSession = true)) stopHost(session.host, "Could not close the session.")
    }

    private fun completeClose(session: Session) {
        if (session.phase == SessionPhase.Closed) return
        session.phase = SessionPhase.Closed
        session.deadline?.cancel()
        session.events.close()
        reservations.remove(session.sessionId, session)
        session.closedResult = session.host.failure?.let { Result.Failure(it) } ?: Result.Success(Unit)
        notifyStateLocked()
        stopIfIdle(session.host)
    }

    private fun stopIfIdle(host: Host) {
        if (retentions.isEmpty() && reservations.values.none { it.host === host && it.phase != SessionPhase.Closed }) stopHost(host, null)
    }

    private fun stopHost(host: Host, message: String?) {
        if (current !== host || host.stopping) return
        host.stopping = true
        host.failure = message?.let { if (host.diagnostics.isBlank()) it else "$it\n${host.diagnostics.trim()}" }
        host.failure?.let { error ->
            reservations.values.filter { it.host === host && it.phase != SessionPhase.Closed }.forEach { reportFailure(it, error) }
        }
        host.commands.cancel()
        host.pumps.cancel()
        releaseProcessLocked(host)
    }

    private fun releaseProcessLocked(host: Host) {
        host.stopResult = null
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
                    is Result.Failure -> active.forEach { it.closedResult = released }
                }
                host.stopResult = released
                notifyStateLocked()
            }
        }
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
