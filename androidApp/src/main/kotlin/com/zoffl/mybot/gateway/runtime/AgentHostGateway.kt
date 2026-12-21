package com.zoffl.mybot.gateway.runtime

import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.util.captureResult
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
import kotlinx.coroutines.flow.FlowCollector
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

    private sealed interface AdmitStep<out T> {
        class Booked<T>(val result: Result<T, String>) : AdmitStep<T>
        sealed interface Wait : AdmitStep<Nothing>
        class WaitHost(val host: Host) : Wait
        class WaitStartup(val startId: Long, val shouldLaunch: Boolean) : Wait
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
        val prepared = storage.prepareSession(sessionId, cwd)
        if (prepared is Result.Failure) return prepared
        val command = buildOpenCommand(sessionId, cwd, owner, displayPolicy, settings)
        return openSessionLoop(sessionId, settings, command)
    }

    private fun buildOpenCommand(
        sessionId: String,
        cwd: String,
        owner: String,
        displayPolicy: DisplayPolicy,
        settings: Boolean,
    ): String = appJson.encodeToString(
        WireHostOpenCommand(
            sessionId = sessionId,
            cwd = cwd,
            settings = settings,
            deviceOwner = owner,
            displayPolicy = displayPolicy.name,
        ),
    )

    private suspend fun openSessionLoop(
        sessionId: String,
        settings: Boolean,
        command: String,
    ): Result<HostSessionKey, String> {
        while (true) {
            val booking = admit { host -> tryBookSessionLocked(host, sessionId, settings, command) }
            if (booking is Result.Failure) return booking
            val outcome = resolveOpenBooking(sessionId, (booking as Result.Success).value)
            if (outcome != null) return outcome
        }
    }

    private suspend fun resolveOpenBooking(sessionId: String, booking: Open): Result<HostSessionKey, String>? = when (booking) {
        is Open.Admitted -> Result.Success(booking.key)
        is Open.Waiting -> awaitPreviousSession(sessionId, booking.session)
    }

    private fun tryBookSessionLocked(
        host: Host,
        sessionId: String,
        settings: Boolean,
        command: String,
    ): Result<Open, String> {
        val previous = reservations[sessionId]
        if (previous != null) return handleExistingReservation(previous)
        return admitNewSessionLocked(host, sessionId, settings, command)
    }

    private fun handleExistingReservation(previous: Session): Result<Open, String> =
        if (previous.phase == SessionPhase.Running && !previous.host.stopping) {
            Result.Failure("The conversation is already open.")
        } else {
            Result.Success(Open.Waiting(previous))
        }

    private fun admitNewSessionLocked(
        host: Host,
        sessionId: String,
        settings: Boolean,
        command: String,
    ): Result<Open, String> {
        if (!enqueue(host, command)) return Result.Failure("The agent host command queue is full.")
        val key = HostSessionKey(nextKey.incrementAndGet())
        val session = Session(key, host, sessionId, settings)
        reservations[sessionId] = session
        sessions[key] = session
        return Result.Success(Open.Admitted(key))
    }

    private suspend fun awaitPreviousSession(sessionId: String, previous: Session): Result<HostSessionKey, String>? {
        signal.first { isSessionClosed(previous) }
        return synchronized(lock) { checkReleasedSessionLocked(sessionId, previous) }
    }

    private fun isSessionClosed(session: Session): Boolean = synchronized(lock) { session.closedResult != null }

    private fun checkReleasedSessionLocked(sessionId: String, previous: Session): Result.Failure<String>? {
        val released = previous.closedResult
        if (released !is Result.Failure) return null
        return failureIfStillReservedLocked(sessionId, previous, released)
    }

    private fun failureIfStillReservedLocked(
        sessionId: String,
        previous: Session,
        released: Result.Failure<String>,
    ): Result.Failure<String>? = if (reservations[sessionId] === previous) released else null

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
        return flow { streamSessionEvents(key, session) }
    }

    private suspend fun FlowCollector<Result<String, String>>.streamSessionEvents(
        key: HostSessionKey,
        session: Session,
    ) {
        for (event in session.events) emit(Result.Success(event))
        val err = finishSessionStream(key, session)
        if (err != null) emit(Result.Failure(err))
    }

    private fun finishSessionStream(key: HostSessionKey, session: Session): String? = synchronized(lock) {
        if (session.phase == SessionPhase.Closed && session.closedAwaited) sessions.remove(key, session)
        session.failure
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
            when (val step = synchronized(lock) { nextAdmitStepLocked(book) }) {
                is AdmitStep.Booked -> return step.result
                is AdmitStep.Wait -> {
                    val failure = awaitAdmitStep(step)
                    if (failure != null) return failure
                }
            }
        }
    }

    private fun <T> nextAdmitStepLocked(book: (Host) -> Result<T, String>): AdmitStep<T> {
        val host = current
        if (host != null) return admitExistingHostLocked(host, book)
        return admitStartupLocked()
    }

    private fun <T> admitExistingHostLocked(host: Host, book: (Host) -> Result<T, String>): AdmitStep<T> {
        if (!host.stopping) return AdmitStep.Booked(book(host))
        if (host.stopResult != null) releaseProcessLocked(host)
        return AdmitStep.WaitHost(host)
    }

    private fun admitStartupLocked(): AdmitStep.WaitStartup {
        if (startupInFlight) return AdmitStep.WaitStartup(startingId, shouldLaunch = false)
        startupInFlight = true
        startingId += 1L
        lastStartupResult = null
        return AdmitStep.WaitStartup(startingId, shouldLaunch = true)
    }

    private suspend fun awaitAdmitStep(step: AdmitStep.Wait): Result.Failure<String>? = when (step) {
        is AdmitStep.WaitHost -> awaitHostStopped(step.host)
        is AdmitStep.WaitStartup -> awaitHostStartup(step.startId, step.shouldLaunch)
    }

    private suspend fun awaitHostStopped(stoppingHost: Host): Result.Failure<String>? {
        signal.first { isHostStoppedOrReplaced(stoppingHost) }
        return synchronized(lock) { hostStopFailureLocked(stoppingHost) }
    }

    private fun isHostStoppedOrReplaced(stoppingHost: Host): Boolean = synchronized(lock) {
        current !== stoppingHost || stoppingHost.stopResult != null
    }

    private fun hostStopFailureLocked(stoppingHost: Host): Result.Failure<String>? {
        val res = if (current === stoppingHost) stoppingHost.stopResult else null
        return res as? Result.Failure<String>
    }

    private suspend fun awaitHostStartup(waitStartId: Long, shouldLaunch: Boolean): Result.Failure<String>? {
        if (shouldLaunch) launchHost(waitStartId)
        signal.first { isStartupCompleted(waitStartId) }
        return synchronized(lock) { startupFailureLocked(waitStartId) }
    }

    private fun isStartupCompleted(waitStartId: Long): Boolean = synchronized(lock) {
        !startupInFlight || startingId != waitStartId
    }

    private fun startupFailureLocked(waitStartId: Long): Result.Failure<String>? {
        val res = if (startingId == waitStartId) lastStartupResult else null
        return res as? Result.Failure<String>
    }

    private fun launchHost(id: Long) {
        scope.launch { runLaunchHost(id) }
    }

    private suspend fun runLaunchHost(id: Long) {
        val process = openHostProcess(id)
        finishHostStartup(id, process)
    }

    private suspend fun openHostProcess(id: Long): Result<LinuxProcessId, String> = try {
        withTimeoutOrNull(30.seconds) { processes.openHost() } ?: Result.Failure("Could not start the agent host.")
    } catch (cancelled: CancellationException) {
        recordCancelledStartup(id)
        throw cancelled
    } catch (error: Exception) {
        Result.Failure(error.message ?: "Could not start the agent host.")
    }

    private fun recordCancelledStartup(id: Long) {
        synchronized(lock) {
            if (startingId == id) cancelInFlightStartupLocked()
        }
    }

    private fun cancelInFlightStartupLocked() {
        if (!startupInFlight) return
        startupInFlight = false
        lastStartupResult = Result.Failure("The agent host startup was cancelled.")
        notifyStateLocked()
    }

    private fun finishHostStartup(id: Long, process: Result<LinuxProcessId, String>) {
        synchronized(lock) {
            if (startingId == id && startupInFlight) {
                startupInFlight = false
                applyStartupResultLocked(process)
                notifyStateLocked()
            }
        }
    }

    private fun applyStartupResultLocked(process: Result<LinuxProcessId, String>) {
        when (process) {
            is Result.Failure -> lastStartupResult = process
            is Result.Success -> {
                val host = Host(process.value, dispatchers.io)
                current = host
                startPumps(host)
                lastStartupResult = Result.Success(Unit)
            }
        }
    }

    private fun startPumps(host: Host) {
        host.pumps.launch { runCommandPump(host) }
        host.pumps.launch { runDiagnosticPump(host) }
        host.pumps.launch { runEventPump(host) }
    }

    private suspend fun runCommandPump(host: Host) {
        var reason: String? = null
        try {
            reason = pumpCommands(host)
        } finally {
            stopHostIfReason(host, reason)
        }
    }

    private suspend fun pumpCommands(host: Host): String? {
        for (command in host.commands) {
            synchronized(lock) { host.queued-- }
            val sent = processes.send(host.process, command + "\n")
            if (sent is Result.Failure) return sent.error
        }
        return null
    }

    private suspend fun runDiagnosticPump(host: Host) {
        var reason: String? = null
        try {
            reason = pumpDiagnostics(host)
        } finally {
            stopHostIfReason(host, reason)
        }
    }

    private suspend fun pumpDiagnostics(host: Host): String? {
        while (true) {
            val result = processes.nextDiagnostic(host.process)
            if (result is Result.Failure) return result.error
            val chunk = (result as Result.Success).value ?: return null
            synchronized(lock) { host.diagnostics = (host.diagnostics + chunk).takeLast(16_384) }
        }
    }

    private suspend fun runEventPump(host: Host) {
        var reason: String? = null
        try {
            reason = pumpEvents(host)
        } finally {
            stopHostOnEventExit(host, reason)
        }
    }

    private suspend fun pumpEvents(host: Host): String {
        while (true) {
            val lineResult = processes.nextLine(host.process)
            if (lineResult is Result.Failure) return lineResult.error
            val line = (lineResult as Result.Success).value ?: return "The agent host stopped."
            val error = dispatchEventLine(host, line)
            if (error != null) return error
        }
    }

    private fun dispatchEventLine(host: Host, line: String): String? {
        val frameResult = captureResult("Invalid agent host response.") {
            appJson.decodeFromString<WireHostEventEnvelope<WireHostEventHeader>>(line)
        }
        if (frameResult is Result.Failure) return frameResult.error
        val frame = (frameResult as Result.Success).value
        if (frame.sessionId.isEmpty()) return "Invalid agent host response."
        deliverEventFrame(host, frame, line)
        return null
    }

    private fun deliverEventFrame(host: Host, frame: WireHostEventEnvelope<WireHostEventHeader>, line: String) {
        synchronized(lock) {
            val session = reservations[frame.sessionId]
            if (session != null && session.host === host && !host.stopping) receive(session, frame.event, line)
        }
    }

    private fun stopHostIfReason(host: Host, reason: String?) {
        if (reason != null) synchronized(lock) { stopHost(host, reason) }
    }

    private fun stopHostOnEventExit(host: Host, reason: String?) {
        synchronized(lock) { stopHost(host, reason ?: "The agent host stopped.") }
    }

    private fun receive(session: Session, header: WireHostEventHeader, line: String) {
        if (isIgnoredHeader(session, header)) return
        if (header.type == "closed") {
            completeClose(session)
            return
        }
        if (header.type == "fatal") receiveFatal(session, header.error)
        else receiveEventLine(session, line)
    }

    private fun isIgnoredHeader(session: Session, header: WireHostEventHeader): Boolean =
        session.phase == SessionPhase.Closed || header.type == "ready"

    private fun receiveFatal(session: Session, error: String?) {
        val message = error ?: defaultFatalMessage(session)
        reportFailure(session, message)
        beginClose(session)
    }

    private fun defaultFatalMessage(session: Session): String =
        if (session.settings) "Provider settings stopped." else "The agent session stopped."

    private fun receiveEventLine(session: Session, line: String) {
        if (session.phase == SessionPhase.Running && session.events.trySend(line).isFailure) {
            reportFailure(session, "The session event queue is full.")
            beginClose(session)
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
        val failure = formatHostFailure(message, host.diagnostics)
        host.failure = failure
        if (failure != null) failActiveSessionsLocked(host, failure)
        host.commands.cancel()
        host.pumps.cancel()
        releaseProcessLocked(host)
    }

    private fun formatHostFailure(message: String?, diagnostics: String): String? {
        if (message == null) return null
        return if (diagnostics.isBlank()) message else "$message\n${diagnostics.trim()}"
    }

    private fun failActiveSessionsLocked(host: Host, error: String) {
        for (session in activeSessionsLocked(host)) reportFailure(session, error)
    }

    private fun activeSessionsLocked(host: Host): List<Session> {
        val active = mutableListOf<Session>()
        for (session in reservations.values) {
            if (session.host === host && session.phase != SessionPhase.Closed) active.add(session)
        }
        return active
    }

    private fun releaseProcessLocked(host: Host) {
        host.stopResult = null
        scope.launch { runReleaseProcess(host) }
    }

    private suspend fun runReleaseProcess(host: Host) {
        val released = processes.release(host.process)
        applyReleaseResult(host, released)
    }

    private fun applyReleaseResult(host: Host, released: Result<Unit, String>) {
        synchronized(lock) {
            val active = activeSessionsLocked(host)
            if (released is Result.Success) handleReleasedHostLocked(host, active)
            else markSessionsReleaseFailed(active, released)
            host.stopResult = released
            notifyStateLocked()
        }
    }

    private fun handleReleasedHostLocked(host: Host, active: List<Session>) {
        current = null
        for (session in active) completeClose(session)
        if (host.failure != null && retentions.isNotEmpty()) recoverRetention()
    }

    private fun markSessionsReleaseFailed(active: List<Session>, released: Result<Unit, String>) {
        for (session in active) session.closedResult = released
    }

    private fun recoverRetention() {
        scope.launch { runRetentionRecovery() }
    }

    private suspend fun runRetentionRecovery() {
        var backoff = 1_000L
        while (true) {
            delay(backoff)
            if (!needsRetentionRecovery()) return
            if (admit { Result.Success(Unit) } is Result.Success) return
            backoff = nextRecoveryBackoff(backoff)
        }
    }

    private fun needsRetentionRecovery(): Boolean = synchronized(lock) {
        retentions.isNotEmpty() && current == null
    }

    private fun nextRecoveryBackoff(backoff: Long): Long = (backoff * 2).coerceAtMost(30_000L)
}
