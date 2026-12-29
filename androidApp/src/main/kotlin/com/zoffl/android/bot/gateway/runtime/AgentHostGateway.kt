package com.zoffl.android.bot.gateway.runtime

import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.seconds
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
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch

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

    private class Session(val host: Host, val sessionId: String, val settings: Boolean) {
        val events = Channel<String>(64)
        var collectorBound = false
        var closedAwaited = false
        var phase = SessionPhase.Running
        var closedResult: Result<Unit, String>? = null
        var deadline: Job? = null
        var failure: String? = null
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
        val command = encodeHostOpenCommand(sessionId, cwd, owner, displayPolicy, settings)
        return runHostOpenLoop(
            tryBook = { admit { host -> tryBookSessionLocked(host, sessionId, settings, command) } },
            awaitPrevious = { previous -> awaitPreviousSession(sessionId, previous) },
        )
    }

    private fun tryBookSessionLocked(
        host: Host,
        sessionId: String,
        settings: Boolean,
        command: String,
    ): Result<HostOpenBooking<Session>, String> {
        val previous = reservations[sessionId]
        if (previous != null) return handleExistingReservation(previous)
        return admitNewSessionLocked(host, sessionId, settings, command)
    }

    private fun handleExistingReservation(previous: Session): Result<HostOpenBooking<Session>, String> =
        if (previous.phase == SessionPhase.Running && !previous.host.stopping) {
            Result.Failure("The conversation is already open.")
        } else {
            Result.Success(HostOpenBooking.Waiting(previous))
        }

    private fun admitNewSessionLocked(
        host: Host,
        sessionId: String,
        settings: Boolean,
        command: String,
    ): Result<HostOpenBooking<Session>, String> {
        if (!enqueue(host, command)) return Result.Failure("The agent host command queue is full.")
        val key = HostSessionKey(nextKey.incrementAndGet())
        val session = Session(host, sessionId, settings)
        reservations[sessionId] = session
        sessions[key] = session
        return Result.Success(HostOpenBooking.Admitted(key))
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
        return streamHostSessionEvents(session.events) { finishSessionStream(key, session) }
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

    private suspend fun <T> admit(book: (Host) -> Result<T, String>): Result<T, String> = runHostAdmissionLoop(
        nextStep = { synchronized(lock) { nextAdmitStepLocked(book) } },
        awaitHostStopped = ::awaitHostStopped,
        awaitStartup = ::awaitHostStartup,
    )

    private fun <T> nextAdmitStepLocked(book: (Host) -> Result<T, String>): HostAdmitStep<T, Host> {
        val host = current
        if (host != null) return admitExistingHostLocked(host, book)
        return admitStartupLocked()
    }

    private fun <T> admitExistingHostLocked(host: Host, book: (Host) -> Result<T, String>): HostAdmitStep<T, Host> {
        if (!host.stopping) return HostAdmitStep.Booked(book(host))
        if (host.stopResult != null) releaseProcessLocked(host)
        return HostAdmitStep.WaitHost(host)
    }

    private fun admitStartupLocked(): HostAdmitStep.WaitStartup {
        if (startupInFlight) return HostAdmitStep.WaitStartup(startingId, shouldLaunch = false)
        startupInFlight = true
        startingId += 1L
        lastStartupResult = null
        return HostAdmitStep.WaitStartup(startingId, shouldLaunch = true)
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
        val process = openAgentHostProcess(processes) { recordCancelledStartup(id) }
        finishHostStartup(id, process)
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
        startAgentHostPumps(
            scope = host.pumps,
            process = host.process,
            commands = host.commands,
            processes = processes,
            onDequeue = { synchronized(lock) { host.queued-- } },
            onDiagnostic = { chunk -> synchronized(lock) { host.diagnostics = (host.diagnostics + chunk).takeLast(16_384) } },
            onFrame = { frame, line -> deliverEventFrame(host, frame, line) },
            onStop = { reason -> stopHostIfReason(host, reason) },
            onEventExit = { reason -> stopHostOnEventExit(host, reason) },
        )
    }

    private fun deliverEventFrame(host: Host, frame: HostEventFrame, line: String) {
        synchronized(lock) {
            val session = reservations[frame.sessionId]
            if (session != null && session.host === host && !host.stopping) receive(session, frame, line)
        }
    }

    private fun stopHostIfReason(host: Host, reason: String?) {
        if (reason != null) synchronized(lock) { stopHost(host, reason) }
    }

    private fun stopHostOnEventExit(host: Host, reason: String?) {
        synchronized(lock) { stopHost(host, reason ?: "The agent host stopped.") }
    }

    private fun receive(session: Session, frame: HostEventFrame, line: String) {
        if (isIgnoredHeader(session, frame)) return
        if (frame.type == "closed") {
            completeClose(session)
            return
        }
        if (frame.type == "fatal") receiveFatal(session, frame.error)
        else receiveEventLine(session, line)
    }

    private fun isIgnoredHeader(session: Session, frame: HostEventFrame): Boolean =
        session.phase == SessionPhase.Closed || frame.type == "ready"

    private fun receiveFatal(session: Session, error: String?) {
        val message = error ?: defaultHostFatalMessage(session.settings)
        reportFailure(session, message)
        beginClose(session)
    }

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
            delay(10.seconds)
            synchronized(lock) {
                if (session.phase == SessionPhase.Closing) stopHost(session.host, "The agent session did not close in time.")
            }
        }
        val command = encodeHostCloseCommand(session.sessionId)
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
        scope.launch { runAgentRetentionRecovery(::needsRetentionRecovery) { admit { Result.Success(Unit) } } }
    }

    private fun needsRetentionRecovery(): Boolean = synchronized(lock) {
        retentions.isNotEmpty() && current == null
    }
}
