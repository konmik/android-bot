package com.zoffl.android.bot.stateful.projects

import com.zoffl.android.bot.gateway.projects.ProjectStore
import com.zoffl.android.bot.gateway.runtime.AgentHostGateway
import com.zoffl.android.bot.gateway.runtime.ChatPrompt
import com.zoffl.android.bot.gateway.runtime.PiSessionGateway
import com.zoffl.android.bot.stateful.chat.ChatConversationData
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.stateful.chat.ConversationDeviceLease
import com.zoffl.android.bot.stateful.chat.ConversationOrigin
import com.zoffl.android.bot.stateful.chat.conversationSubmission
import com.zoffl.android.bot.stateful.chat.data
import com.zoffl.android.bot.stateful.chat.displayPolicy
import com.zoffl.android.bot.stateful.chat.leaseRequiresAccess
import com.zoffl.android.bot.stateful.chat.showIn
import com.zoffl.android.bot.stateful.chat.withData
import com.zoffl.android.bot.stateful.device.AndroidDeviceControl
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.Stateful
import com.zoffl.android.bot.util.UiText
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.stateful
import java.util.UUID
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class ProjectSession(
    private val host: AgentHostGateway,
    private val device: AndroidDeviceControl,
    private val store: ProjectStore,
    private val dispatchers: AppDispatchers,
    private val location: SessionLocation,
) {
    private class Worker(
        val gateway: PiSessionGateway,
        val device: ConversationDeviceLease,
        val origin: ConversationOrigin,
        val gate: Mutex = Mutex(),
    ) : SessionWorkerHandle {
        lateinit var runner: Job
        var deviceObserver: Job? = null

        override fun origin(): ConversationOrigin = origin
        override suspend fun <T> withGate(block: suspend () -> T): T = gate.withLock { block() }
        override suspend fun steer(prompt: ChatPrompt): Result<Unit, String> = gateway.steer(prompt)
        override suspend fun stop(): Result<Unit, String> = gateway.stop()
        override suspend fun clear(): Result<Unit, String> = gateway.clear()
        override suspend fun loadHistory(cursor: String): Result<Unit, String> = gateway.loadHistory(cursor)
        override fun closeGateway() = gateway.close()
        override suspend fun finishDevice(): Result<Unit, String> = device.finish()
    }

    private inner class CommandHost : SessionCommandHost {
        override fun currentDetails(): ProjectSessionDetails = currentLocal()
        override fun updateDetails(transform: (ProjectSessionDetails) -> ProjectSessionDetails) = updateLocal(transform)
        override fun touch() = this@ProjectSession.touch()
        override fun publishFailure(message: String) = this@ProjectSession.publishFailure(message)
        override fun available(): Result<Unit, String> = this@ProjectSession.available()
        override fun emitRejected(prompt: ChatPrompt) { mutableRejected.tryEmit(prompt) }
        override fun failWorker(worker: SessionWorkerHandle, message: String) {
            val active = worker as? Worker ?: return
            this@ProjectSession.failWorker(active, message)
        }
        override fun currentActiveWorker(): SessionWorkerHandle? = this@ProjectSession.currentActiveWorker()
        override fun isCurrentWorker(worker: SessionWorkerHandle): Boolean = this@ProjectSession.isCurrentWorker(worker)
        override fun isWorkerChangedOrTerminal(worker: SessionWorkerHandle, phase: SessionWorkerPhase): Boolean =
            this@ProjectSession.isWorkerChangedOrTerminal(worker, phase)
        override fun launchOnScope(block: suspend () -> Unit) { scope.launch { block() } }
        override suspend fun <T> withAdmission(block: suspend () -> Result<T, String>): Result<T, String> =
            this@ProjectSession.withAdmission(block)
        override suspend fun <T> withGate(block: suspend () -> T): T = gate.withLock { block() }
        override suspend fun <T> withScheduledTurnGate(block: suspend () -> T): T = scheduledTurnGate.withLock { block() }
        override suspend fun awaitState(predicate: (ProjectSessionState) -> Boolean): ProjectSessionState = state.first(predicate)
        override suspend fun ensureLoadedLocked(origin: ConversationOrigin?, scheduledId: Long?): Result<SessionWorkerHandle, String> =
            this@ProjectSession.ensureLoadedLocked(origin ?: location.origin, scheduledId)
        override suspend fun closeLoadedLocked(): Result<Unit, String> = this@ProjectSession.closeLoadedLocked()
        override suspend fun submitToWorker(worker: SessionWorkerHandle, prompt: ChatPrompt): Result<Unit, String> {
            val active = worker as? Worker ?: return Result.Failure("The conversation changed.")
            return this@ProjectSession.submitToWorker(active, prompt)
        }
        override suspend fun runOnIoNonCancellable(block: suspend () -> Unit) {
            withContext(NonCancellable + dispatchers.io) { block() }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val gate = Mutex()
    private val scheduledTurnGate = Mutex()
    private val lock = Any()
    private var activeWorker: Worker? = null
    private var idleJob: Job? = null
    private var instructionsJob: Job? = null
    private val projectFolder = projectFolderFromCwd(location.cwd)

    private val stateful: Stateful<ProjectSessionState> = stateful(
        scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate),
        initial = projectSessionState(location, ProjectSessionDetails(ChatState.NotStarted(ChatConversationData(cwd = location.cwd)))),
        reduce = { this },
        combined = emptyFlow<Unit>(),
    )
    val state: StateFlow<ProjectSessionState> = stateful.state
    private val mutableRejected = MutableSharedFlow<ChatPrompt>(extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val rejectedPrompts: Flow<ChatPrompt> = mutableRejected.asSharedFlow()

    private val commandHost = CommandHost()
    private val receiver = ProjectSessionReceiver(commandHost)
    private val commands = ProjectSessionCommands(commandHost)
    private val scheduledTurn = ProjectSessionScheduledTurn(commandHost, commands)

    private fun updateLocal(transform: (ProjectSessionDetails) -> ProjectSessionDetails): Pair<ProjectSessionDetails, ProjectSessionState> {
        stateful.update { projectSessionState(location, transform(details)) }
        val current = state.value
        scheduleIdleCheck(current)
        scheduleInstructionsLoad(current.details, current)
        return current.details to current
    }

    private fun currentLocal(): ProjectSessionDetails = state.value.details

    private fun touch() {
        stateful.update { projectSessionState(location, details.copy(idleRevision = details.idleRevision + 1L)) }
        scheduleIdleCheck(state.value)
    }

    private fun scheduleIdleCheck(snapshot: ProjectSessionState) {
        synchronized(lock) {
            if (!canUnloadWhenIdle(snapshot)) {
                cancelIdleCheckLocked()
                return
            }
            startIdleCheckLocked()
        }
    }

    private fun cancelIdleCheckLocked() {
        idleJob?.cancel()
        idleJob = null
        stateful.update { copy(details = details.copy(scheduledIdleRevision = -1L)) }
    }

    private fun startIdleCheckLocked() {
        val rev = state.value.details.idleRevision
        if (isIdleCheckScheduledFor(rev)) return
        idleJob?.cancel()
        stateful.update { copy(details = details.copy(scheduledIdleRevision = rev)) }
        idleJob = scope.launch { runIdleUnload(rev) }
    }

    private fun isIdleCheckScheduledFor(rev: Long): Boolean {
        val job = idleJob
        return job != null && job.isActive && state.value.details.scheduledIdleRevision == rev
    }

    private suspend fun runIdleUnload(rev: Long) {
        delay(10.minutes)
        val result = gate.withLock { closeIfStillIdleLocked(rev) }
        if (result is Result.Failure) publishFailure(result.error)
    }

    private fun isStillIdleAtRevision(current: ProjectSessionState, rev: Long): Boolean =
        current.details.idleRevision == rev && canUnloadWhenIdle(current)

    private suspend fun closeIfStillIdleLocked(rev: Long): Result<Unit, String>? =
        if (isStillIdleAtRevision(state.value, rev)) closeLoadedLocked() else null

    private fun scheduleInstructionsLoad(data: ProjectSessionDetails, snapshot: ProjectSessionState) {
        val folder = projectFolder ?: return
        if (!snapshot.hasConfirmedEmptyHistory) {
            cancelInstructionsLoad()
            return
        }
        val rev = snapshot.chat.data.historyPageRevision
        if (data.instructionsRevision != rev) startInstructionsLoad(folder, rev)
    }

    private fun cancelInstructionsLoad() {
        synchronized(lock) {
            instructionsJob?.cancel()
            instructionsJob = null
        }
    }

    private fun startInstructionsLoad(folder: String, rev: Long) {
        synchronized(lock) {
            if (state.value.details.instructionsRevision == rev) return
            stateful.update { projectSessionState(location, details.copy(instructionsRevision = rev, botInstructions = null)) }
            instructionsJob?.cancel()
            instructionsJob = scope.launch { loadInstructionsForRevision(folder, rev) }
        }
    }

    private suspend fun loadInstructionsForRevision(folder: String, rev: Long) {
        val text = nonBlankInstruction(store.readInstructions(folder))
        currentCoroutineContext().ensureActive()
        updateLocal { current -> applyLoadedInstructions(current, rev, text) }
    }

    fun setActiveViewer(active: Boolean) {
        updateLocal { current ->
            if (current.activeViewer == active) current
            else current.copy(activeViewer = active, idleRevision = current.idleRevision + 1L)
        }
    }

    fun reserveBackup(): Boolean {
        val token = UUID.randomUUID().toString()
        stateful.update {
            if (!permitsBackup(details)) this
            else copy(details = details.copy(backupHeld = true, backupToken = token))
        }
        return state.value.details.backupToken == token
    }

    fun releaseBackup() {
        stateful.update { copy(details = details.copy(backupHeld = false, backupToken = null)) }
    }

    private suspend fun <T> withAdmission(block: suspend () -> Result<T, String>): Result<T, String> = withContext(dispatchers.io) {
        if (currentLocal().backupHeld) Result.Failure("A project backup is being captured.") else block()
    }

    private fun publishFailure(message: String) {
        updateLocal { it.copy(chat = it.chat.withData(it.chat.data.copy(error = UiText.Literal(message)))) }
    }

    private fun available(): Result<Unit, String> =
        if (currentLocal().availability == SessionAvailability.Open) Result.Success(Unit) else Result.Failure("The conversation is unavailable.")

    private fun emitDroppedFor(closeToken: String) {
        val current = state.value.details
        if (current.closingToken == closeToken) {
            current.lastDroppedPrompt?.let { mutableRejected.tryEmit(it) }
        }
    }

    private fun failWorker(worker: Worker, message: String) {
        val closeToken = UUID.randomUUID().toString()
        updateLocal { current ->
            if (activeWorker !== worker) current else beginClosingDetails(current, closeToken, message)
        }
        emitDroppedFor(closeToken)
        worker.gateway.close()
    }

    private fun startWorker(origin: ConversationOrigin): Worker {
        val workerLocation = location.copy(origin = origin)
        val gateway = PiSessionGateway(host, dispatchers.io)
        val lease = ConversationDeviceLease(device, workerLocation, dispatchers)
        val worker = Worker(gateway, lease, origin)
        synchronized(lock) { activeWorker = worker }
        updateLocal(::startingWorkerDetails)
        val owner = lease.start()
        worker.deviceObserver = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            lease.state.collect { leaseState ->
                val needs = leaseRequiresAccess(leaseState)
                updateLocal { current -> if (activeWorker === worker) current.copy(requiresDeviceAccess = needs) else current }
            }
        }
        worker.runner = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            runWorkerSession(worker, owner)
        }
        touch()
        return worker
    }

    private suspend fun runWorkerSession(worker: Worker, owner: Result<String, String>) {
        try {
            openWorkerGateway(worker, owner)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            failWorker(worker, workerReadErrorMessage(error))
        } finally {
            withContext(NonCancellable) { cleanupWorker(worker) }
        }
    }

    private suspend fun openWorkerGateway(worker: Worker, owner: Result<String, String>) {
        if (owner is Result.Failure) {
            failWorker(worker, owner.error)
            return
        }
        val ownerId = (owner as Result.Success).value
        worker.gateway.open(location.id, location.cwd, ownerId, worker.device.state.value.displayPolicy)
            .collect { receiver.receive(worker, it) }
    }

    private fun workerReadErrorMessage(error: Exception): String =
        error.message ?: "Could not read the conversation."

    private suspend fun cleanupWorker(worker: Worker) {
        val closeToken = UUID.randomUUID().toString()
        updateLocal { current -> closeIfCurrentWorker(worker, current, closeToken) }
        emitDroppedFor(closeToken)
        worker.gateway.close()
        val closure = awaitWorkerClosure(worker)
        cancelDeviceObserver(worker)
        updateLocal { current -> markWorkerClosedIfCurrent(worker, current, closure) }
    }

    private suspend fun awaitWorkerClosure(worker: Worker): Result<Unit, String> {
        val gatewayResult = worker.gateway.awaitClosed()
        return worker.device.close(gatewayResult)
    }

    private fun closeIfCurrentWorker(worker: Worker, current: ProjectSessionDetails, closeToken: String): ProjectSessionDetails =
        if (activeWorker !== worker) current else beginClosingDetails(current, closeToken, "The conversation stopped.")

    private fun cancelDeviceObserver(worker: Worker) {
        worker.deviceObserver?.cancel()
    }

    private fun markWorkerClosedIfCurrent(
        worker: Worker,
        current: ProjectSessionDetails,
        closure: Result<Unit, String>,
    ): ProjectSessionDetails =
        if (activeWorker === worker) current.copy(workerPhase = SessionWorkerPhase.Closed, workerClosure = closure) else current

    private suspend fun ensureLoadedLocked(origin: ConversationOrigin = location.origin, scheduledId: Long? = null): Result<Worker, String> {
        available().getOrElse { return Result.Failure(it) }
        val existing = synchronized(lock) { activeWorker }
        if (existing != null) {
            if (!isWorkerTerminal(currentLocal().workerPhase)) return Result.Success(existing)
            closeLoadedLocked().getOrElse { return Result.Failure(it) }
        }
        available().getOrElse { return Result.Failure(it) }
        currentCoroutineContext().ensureActive()
        val worker = startWorker(origin)
        if (scheduledId != null) updateLocal { it.copy(activeScheduledId = scheduledId) }
        return Result.Success(worker)
    }

    private fun currentActiveWorker(): Worker? = synchronized(lock) { activeWorker }

    private fun isCurrentWorker(worker: SessionWorkerHandle): Boolean = synchronized(lock) { activeWorker === worker }

    private fun isWorkerChangedOrTerminal(worker: SessionWorkerHandle, phase: SessionWorkerPhase): Boolean =
        !isCurrentWorker(worker) || isWorkerTerminal(phase)

    private suspend fun submitToWorker(worker: Worker, prompt: ChatPrompt): Result<Unit, String> = worker.gate.withLock {
        val current = currentLocal()
        if (!canSubmitNow(current)) return Result.Failure("The conversation is not ready for a message.")
        worker.device.resume().getOrElse { return Result.Failure(it) }
        val submitted = ChatPrompt(prompt.text, prompt.images.toList())
        worker.gateway.prompt(submitted).getOrElse {
            failWorker(worker, it)
            return Result.Failure(it)
        }
        val submission = conversationSubmission(UUID.randomUUID().toString(), current.chat, submitted)
        updateLocal {
            if (isWorkerTerminal(it.workerPhase)) it else it.copy(
                queuedPrompt = null,
                submission = submission,
                steering = null,
                chat = submission.showIn(it.chat),
            )
        }
        if (isWorkerTerminal(currentLocal().workerPhase)) Result.Failure("The conversation closed while sending.")
        else { touch(); Result.Success(Unit) }
    }

    suspend fun open(): Result<Unit, String> = commands.open()

    suspend fun send(prompt: ChatPrompt): Result<Unit, String> = commands.send(prompt)

    suspend fun steer(prompt: ChatPrompt): Result<Unit, String> = commands.steer(prompt)

    suspend fun stop(): Result<Unit, String> = commands.stop()

    suspend fun clear(): Result<Unit, String> = commands.clear()

    suspend fun loadOlder(): Result<Unit, String> = commands.loadOlder()

    suspend fun runScheduledTurn(prompt: String): Result<String?, String> = scheduledTurn.run(prompt)

    private suspend fun closeLoadedLocked(): Result<Unit, String> {
        val current = synchronized(lock) { activeWorker } ?: return Result.Success(Unit)
        val closeToken = UUID.randomUUID().toString()
        updateLocal { data -> beginClosingDetails(data, closeToken) }
        emitDroppedFor(closeToken)
        current.gateway.close()
        withContext(NonCancellable) {
            current.runner.join()
        }
        if (synchronized(lock) { activeWorker !== current }) return Result.Success(Unit)
        val result = currentLocal().workerClosure
        if (result is Result.Failure) {
            updateLocal { it.copy(chat = it.chat.withData(it.chat.data.copy(error = it.chat.data.error ?: UiText.Literal(result.error)))) }
            return result
        }
        synchronized(lock) { activeWorker = null }
        updateLocal { it.copy(workerPhase = SessionWorkerPhase.Unloaded) }
        return result
    }

    suspend fun markDeleting() = gate.withLock {
        if (currentLocal().availability != SessionAvailability.Retired) updateLocal { it.copy(availability = SessionAvailability.Deleting) }
    }

    suspend fun restore() = gate.withLock {
        if (currentLocal().availability == SessionAvailability.Deleting) updateLocal { it.copy(availability = SessionAvailability.Open) }
    }

    suspend fun suspendAdmission() = gate.withLock {
        if (currentLocal().availability == SessionAvailability.Open) updateLocal { it.copy(availability = SessionAvailability.Suspended) }
    }

    suspend fun resumeAdmission() = gate.withLock {
        if (currentLocal().availability == SessionAvailability.Suspended) updateLocal { it.copy(availability = SessionAvailability.Open) }
    }

    suspend fun unload(): Result<Unit, String> = withContext(dispatchers.io) {
        updateLocal { it.copy(unloading = true) }
        try {
            state.first { it.scheduled == 0 }
            gate.withLock { closeLoadedLocked() }
        } finally {
            withContext(NonCancellable) { updateLocal { it.copy(unloading = false) } }
        }
    }

    suspend fun retire(): Result<Unit, String> {
        gate.withLock { updateLocal { it.copy(availability = SessionAvailability.Retired) } }
        val result = unload()
        scope.cancel()
        return result
    }
}
