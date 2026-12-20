package com.zoffl.mybot.stateful.projects

import android.util.Log
import com.zoffl.mybot.gateway.projects.ProjectStore
import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import com.zoffl.mybot.gateway.runtime.ChatContent
import com.zoffl.mybot.gateway.runtime.ChatMessage
import com.zoffl.mybot.gateway.runtime.ChatPrompt
import com.zoffl.mybot.gateway.runtime.ChatRole
import com.zoffl.mybot.gateway.runtime.PiActivity
import com.zoffl.mybot.gateway.runtime.PiSessionEvent
import com.zoffl.mybot.gateway.runtime.PiSessionGateway
import com.zoffl.mybot.gateway.runtime.chatMessageText
import com.zoffl.mybot.stateful.chat.ChatConversationData
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.stateful.chat.data
import com.zoffl.mybot.stateful.chat.displayPolicy
import com.zoffl.mybot.stateful.chat.ConversationDeviceLease
import com.zoffl.mybot.stateful.chat.ConversationOrigin
import com.zoffl.mybot.stateful.chat.ConversationSubmission
import com.zoffl.mybot.stateful.chat.chatPhaseOf
import com.zoffl.mybot.stateful.chat.conversationSubmission
import com.zoffl.mybot.stateful.chat.finishIn
import com.zoffl.mybot.stateful.chat.leaseRequiresAccess
import com.zoffl.mybot.stateful.chat.observe
import com.zoffl.mybot.stateful.chat.receive
import com.zoffl.mybot.stateful.chat.restoreDraft
import com.zoffl.mybot.stateful.chat.showIn
import com.zoffl.mybot.stateful.chat.withData
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.stateful
import java.util.UUID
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

enum class SessionAvailability { Open, Suspended, Deleting, Retired }

enum class SessionWorkerPhase { Unloaded, Starting, Active, Closing, Closed }

enum class SessionControlKind { Stop, Clear }

data class QueuedSessionPrompt(val id: String, val prompt: ChatPrompt)

data class SessionControlResult(val id: Long, val result: Result<Unit, String>)

data class ProjectSessionDetails(
    val chat: ChatState,
    val workerPhase: SessionWorkerPhase = SessionWorkerPhase.Unloaded,
    val workerClosure: Result<Unit, String> = Result.Success(Unit),
    val queuedPrompt: QueuedSessionPrompt? = null,
    val submission: ConversationSubmission? = null,
    val steering: ChatPrompt? = null,
    val pendingControlId: Long? = null,
    val pendingControlKind: SessionControlKind? = null,
    val lastControl: SessionControlResult? = null,
    val scheduledCount: Int = 0,
    val activeScheduledId: Long? = null,
    val historyRequests: Int = 0,
    val unloading: Boolean = false,
    val backupHeld: Boolean = false,
    val availability: SessionAvailability = SessionAvailability.Open,
    val requiresDeviceAccess: Boolean = false,
    val botInstructions: String? = null,
    val instructionsRevision: Long = -1L,
    val idleRevision: Long = 0L,
    val scheduledIdleRevision: Long = -1L,
    val backupToken: String? = null,
    val closingToken: String? = null,
    val lastDroppedPrompt: ChatPrompt? = null,
)

data class ProjectSessionState(
    val id: String,
    val cwd: String,
    val chat: ChatState,
    val activity: ChatPhase? = null,
    val scheduled: Int = 0,
    val pending: Boolean = false,
    val loaded: Boolean = false,
    val closing: Boolean = false,
    val unloading: Boolean = false,
    val availability: SessionAvailability = SessionAvailability.Open,
    val hasConfirmedEmptyHistory: Boolean = false,
    val botInstructions: String? = null,
    val details: ProjectSessionDetails = ProjectSessionDetails(chat),
)

private fun isWorkerLoaded(phase: SessionWorkerPhase) = phase != SessionWorkerPhase.Unloaded
private fun isWorkerTerminal(phase: SessionWorkerPhase) = phase == SessionWorkerPhase.Closing || phase == SessionWorkerPhase.Closed

private fun canSubmitNow(d: ProjectSessionDetails): Boolean =
    d.workerPhase == SessionWorkerPhase.Active && d.chat is ChatState.Ready && !d.chat.data.agentBusy &&
        !d.chat.data.loadingHistory && d.pendingControlKind == null

private fun permitsBackup(d: ProjectSessionDetails): Boolean {
    if (d.backupHeld || d.scheduledCount > 0 || d.historyRequests > 0 || d.pendingControlId != null || d.queuedPrompt != null || d.unloading) return false
    return when (d.workerPhase) {
        SessionWorkerPhase.Unloaded -> true
        SessionWorkerPhase.Starting, SessionWorkerPhase.Closing -> false
        SessionWorkerPhase.Closed -> d.workerClosure is Result.Success
        SessionWorkerPhase.Active -> canSubmitNow(d) && d.chat.data.activity == PiActivity.Idle && d.submission == null && d.steering == null
    }
}

private fun canUnloadWhenIdle(s: ProjectSessionState): Boolean =
    s.availability == SessionAvailability.Open && s.loaded && !s.closing && !s.unloading && s.scheduled == 0 && !s.pending &&
        s.activity != ChatPhase.Starting && s.activity != ChatPhase.Responding && s.activity != ChatPhase.Finishing

private fun projectState(location: SessionLocation, local: ProjectSessionDetails): ProjectSessionState {
    val requiresAccess = !isWorkerTerminal(local.workerPhase) && local.requiresDeviceAccess
    var chat = local.chat.withData(local.chat.data.copy(cwd = location.cwd, requiresDeviceControlAccess = requiresAccess))
    local.queuedPrompt?.let { queued ->
        val msg = ChatMessage(ChatRole.User, buildList {
            if (queued.prompt.text.isNotEmpty()) add(ChatContent.Text(queued.prompt.text))
            addAll(queued.prompt.images.map { ChatContent.Image(it) })
        }, id = queued.id)
        chat = chat.withData(chat.data.copy(messages = chat.data.messages + msg))
    }
    if (local.historyRequests > 0) chat = chat.withData(chat.data.copy(loadingHistory = true))
    val closing = local.workerPhase == SessionWorkerPhase.Closing
    val phase = chatPhaseOf(chat)
    val activity = when {
        closing || phase == ChatPhase.Finishing -> ChatPhase.Finishing
        local.queuedPrompt != null || phase == ChatPhase.Starting -> ChatPhase.Starting
        local.scheduledCount > 0 || chat.data.agentBusy || chat.data.loadingHistory ||
            local.pendingControlKind != null || phase == ChatPhase.Responding -> ChatPhase.Responding
        isWorkerLoaded(local.workerPhase) -> phase
        else -> null
    }
    val emptyHistory = local.workerPhase == SessionWorkerPhase.Active && chat is ChatState.Ready &&
        chat.data.messages.isEmpty() && !chat.data.hasOlderMessages && !chat.data.loadingHistory
    return ProjectSessionState(
        id = location.id,
        cwd = location.cwd,
        chat = chat,
        activity = activity,
        scheduled = local.scheduledCount,
        pending = local.queuedPrompt != null || local.historyRequests > 0,
        loaded = isWorkerLoaded(local.workerPhase),
        closing = closing,
        unloading = local.unloading,
        availability = local.availability,
        hasConfirmedEmptyHistory = emptyHistory,
        botInstructions = if (emptyHistory) local.botInstructions else null,
        details = local,
    )
}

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
    ) {
        lateinit var runner: Job
        var deviceObserver: Job? = null
    }

    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val gate = Mutex()
    private val scheduledTurnGate = Mutex()
    private val lock = Any()
    private val projectFolder = location.cwd.takeIf { it.startsWith("/projects/") }
        ?.removePrefix("/projects/")?.takeIf { it.isNotEmpty() && '/' !in it }

    private var activeWorker: Worker? = null
    private var idleJob: Job? = null
    private var instructionsJob: Job? = null

    private val stateful: Stateful<ProjectSessionState> = stateful(
        scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate),
        initial = projectState(location, ProjectSessionDetails(ChatState.NotStarted(ChatConversationData(cwd = location.cwd)))),
        reduce = { this },
        combined = emptyFlow<Unit>(),
    )
    val state: StateFlow<ProjectSessionState> = stateful.state
    private val mutableRejected = MutableSharedFlow<ChatPrompt>(extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val rejectedPrompts: Flow<ChatPrompt> = mutableRejected.asSharedFlow()

    private fun updateLocal(transform: (ProjectSessionDetails) -> ProjectSessionDetails): Pair<ProjectSessionDetails, ProjectSessionState> {
        stateful.update { projectState(location, transform(details)) }
        val current = state.value
        scheduleIdleCheck(current)
        scheduleInstructionsLoad(current.details, current)
        return current.details to current
    }

    private fun currentLocal(): ProjectSessionDetails = state.value.details

    private fun touch() {
        stateful.update { projectState(location, details.copy(idleRevision = details.idleRevision + 1L)) }
        scheduleIdleCheck(state.value)
    }

    private fun scheduleIdleCheck(snapshot: ProjectSessionState) {
        synchronized(lock) {
            if (!canUnloadWhenIdle(snapshot)) {
                idleJob?.cancel()
                idleJob = null
                stateful.update { copy(details = details.copy(scheduledIdleRevision = -1L)) }
                return
            }
            val rev = state.value.details.idleRevision
            if (idleJob?.isActive == true && state.value.details.scheduledIdleRevision == rev) return
            idleJob?.cancel()
            stateful.update { copy(details = details.copy(scheduledIdleRevision = rev)) }
            idleJob = scope.launch {
                delay(600_000L)
                val result = gate.withLock {
                    val current = state.value
                    val stillIdle = current.details.idleRevision == rev && canUnloadWhenIdle(current)
                    if (stillIdle) closeLoadedLocked() else null
                }
                result?.getOrElse { publishFailure(it) }
            }
        }
    }

    private fun scheduleInstructionsLoad(data: ProjectSessionDetails, snapshot: ProjectSessionState) {
        val folder = projectFolder ?: return
        if (!snapshot.hasConfirmedEmptyHistory) {
            synchronized(lock) { instructionsJob?.cancel(); instructionsJob = null }
            return
        }
        val rev = snapshot.chat.data.historyPageRevision
        if (data.instructionsRevision == rev) return
        synchronized(lock) {
            if (state.value.details.instructionsRevision == rev) return
            stateful.update { projectState(location, details.copy(instructionsRevision = rev, botInstructions = null)) }
            instructionsJob?.cancel()
            instructionsJob = scope.launch {
                val text = store.readInstructions(folder).getOrElse { null }?.takeUnless { it.isBlank() }
                currentCoroutineContext().ensureActive()
                updateLocal { current ->
                    if (current.instructionsRevision == rev && current.chat.data.historyPageRevision == rev) {
                        current.copy(botInstructions = text)
                    } else current
                }
            }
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
        updateLocal { it.copy(chat = it.chat.withData(it.chat.data.copy(error = message))) }
    }

    private fun available(): Result<Unit, String> =
        if (currentLocal().availability == SessionAvailability.Open) Result.Success(Unit) else Result.Failure("The conversation is unavailable.")

    private fun beginClosing(data: ProjectSessionDetails, closeToken: String, error: String? = null): ProjectSessionDetails {
        if (!isWorkerLoaded(data.workerPhase) || isWorkerTerminal(data.workerPhase)) return data
        val recoveredChat = data.submission?.restoreDraft(data.chat) ?: data.chat
        val dropped = data.steering ?: data.queuedPrompt?.prompt
            ?: data.submission?.takeUnless { it.accepted }?.prompt
        val baseData = recoveredChat.data.copy(
            error = error ?: recoveredChat.data.error,
            agentBusy = false,
            loadingHistory = false,
            activity = PiActivity.Idle,
            requiresDeviceControlAccess = false,
        )
        val nextChat = when {
            error != null -> ChatState.Failed(baseData, error)
            recoveredChat is ChatState.Starting || recoveredChat is ChatState.Responding ||
                recoveredChat is ChatState.Clearing || recoveredChat is ChatState.Finishing -> ChatState.Ready(baseData)
            else -> recoveredChat.withData(baseData)
        }
        return data.copy(
            workerPhase = SessionWorkerPhase.Closing,
            queuedPrompt = null,
            submission = null,
            steering = null,
            pendingControlId = null,
            pendingControlKind = null,
            requiresDeviceAccess = false,
            chat = nextChat,
            closingToken = closeToken,
            lastDroppedPrompt = dropped,
        )
    }

    private fun emitDroppedFor(closeToken: String) {
        val current = state.value.details
        if (current.closingToken == closeToken) {
            current.lastDroppedPrompt?.let { mutableRejected.tryEmit(it) }
        }
    }

    private fun failWorker(worker: Worker, message: String) {
        val closeToken = UUID.randomUUID().toString()
        updateLocal { current ->
            if (activeWorker !== worker) current else beginClosing(current, closeToken, message)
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
        updateLocal {
            it.copy(
                workerPhase = SessionWorkerPhase.Starting,
                queuedPrompt = null,
                submission = null,
                steering = null,
                pendingControlId = null,
                pendingControlKind = null,
                lastControl = null,
                requiresDeviceAccess = false,
                chat = ChatState.Starting(it.chat.data.copy(error = null, historyCursor = null)),
            )
        }
        val owner = lease.start()
        worker.deviceObserver = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            lease.state.collect { leaseState ->
                val needs = leaseRequiresAccess(leaseState)
                updateLocal { current -> if (activeWorker === worker) current.copy(requiresDeviceAccess = needs) else current }
            }
        }
        worker.runner = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                when (owner) {
                    is Result.Success -> gateway.open(location.id, location.cwd, owner.value, lease.state.value.displayPolicy)
                        .collect { receive(worker, it) }
                    is Result.Failure -> failWorker(worker, owner.error)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                failWorker(worker, error.message ?: "Could not read the conversation.")
            } finally {
                withContext(NonCancellable) {
                    val closeToken = UUID.randomUUID().toString()
                    updateLocal { current ->
                        if (activeWorker !== worker) current else beginClosing(current, closeToken, "The conversation stopped.")
                    }
                    emitDroppedFor(closeToken)
                    gateway.close()
                    val closure = lease.close(gateway.awaitClosed())
                    worker.deviceObserver?.cancel()
                    updateLocal { current ->
                        if (activeWorker === worker) current.copy(workerPhase = SessionWorkerPhase.Closed, workerClosure = closure) else current
                    }
                }
            }
        }
        touch()
        return worker
    }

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

    private suspend fun receive(worker: Worker, event: PiSessionEvent) {
        var settledAfterFinishing: ProjectSessionDetails? = null
        var shouldDispatchQueued = false
        var rejectedToEmit: ChatPrompt? = null
        worker.gate.withLock {
            val current = currentLocal()
            if (synchronized(lock) { activeWorker !== worker } || !isWorkerLoaded(current.workerPhase) || isWorkerTerminal(current.workerPhase)) return
            if (event is PiSessionEvent.Fatal) {
                failWorker(worker, event.error)
                return
            }
            val controlKind = when (event) {
                is PiSessionEvent.StopReply -> SessionControlKind.Stop
                is PiSessionEvent.ClearReply -> SessionControlKind.Clear
                else -> null
            }
            if (controlKind != null && current.pendingControlKind != controlKind) return
            val controlAccepted = when (event) {
                is PiSessionEvent.StopReply -> event.accepted
                is PiSessionEvent.ClearReply -> event.accepted
                else -> false
            }
            val controlError = when (event) {
                is PiSessionEvent.StopReply -> event.error
                is PiSessionEvent.ClearReply -> event.error
                else -> null
            }
            val observation = current.submission?.takeUnless { controlAccepted }?.observe(current.chat, event)
            val received = observation?.chat ?: current.chat.receive(event)
            val settled = if (controlAccepted) current.submission?.finishIn(received) ?: received else received
            if (observation?.rejected == true) rejectedToEmit = current.submission.prompt
            if (event is PiSessionEvent.SteerReply && !event.accepted && current.steering != null) {
                rejectedToEmit = current.steering
            }
            val controlledChat = if (controlKind == SessionControlKind.Clear && controlAccepted) {
                settled.withData(settled.data.copy(error = null))
            } else settled
            val controlOutcome = if (controlKind != null) {
                SessionControlResult(
                    current.pendingControlId ?: 0L,
                    if (controlAccepted) Result.Success(Unit) else Result.Failure(controlError ?: "The chat control failed."),
                )
            } else current.lastControl
            val next = current.copy(
                workerPhase = if (event is PiSessionEvent.Snapshot) SessionWorkerPhase.Active else current.workerPhase,
                chat = controlledChat,
                pendingControlId = if (controlKind != null) null else current.pendingControlId,
                pendingControlKind = if (controlKind != null) null else current.pendingControlKind,
                lastControl = controlOutcome,
                submission = observation?.submission?.takeUnless { it.complete },
                steering = if (event is PiSessionEvent.SteerReply || controlAccepted) null else current.steering,
            )
            if (current.chat is ChatState.Responding && next.chat is ChatState.Ready && !isWorkerTerminal(next.workerPhase)) {
                updateLocal {
                    next.copy(
                        pendingControlId = current.pendingControlId,
                        pendingControlKind = current.pendingControlKind,
                        lastControl = current.lastControl,
                        chat = ChatState.Finishing(next.chat.data),
                    )
                }
                settledAfterFinishing = next
            } else {
                updateLocal { next }
                if (isWorkerTerminal(next.workerPhase)) worker.gateway.close()
                else if (canSubmitNow(next)) {
                    touch()
                    if (next.queuedPrompt != null && next.availability == SessionAvailability.Open) shouldDispatchQueued = true
                }
            }
        }
        rejectedToEmit?.let { mutableRejected.tryEmit(it) }
        settledAfterFinishing?.let { settled ->
            when (val finished = worker.device.finish()) {
                is Result.Failure -> failWorker(worker, finished.error)
                is Result.Success -> {
                    updateLocal { current ->
                        if (activeWorker !== worker || isWorkerTerminal(current.workerPhase)) current
                        else current.copy(
                            workerPhase = settled.workerPhase,
                            chat = settled.chat,
                            pendingControlId = settled.pendingControlId,
                            pendingControlKind = settled.pendingControlKind,
                            lastControl = settled.lastControl,
                            submission = settled.submission,
                            steering = settled.steering,
                        )
                    }
                    touch()
                }
            }
        }
        if (shouldDispatchQueued) scope.launch { dispatchQueued(worker) }
    }

    private suspend fun dispatchQueued(worker: Worker) {
        gate.withLock {
            val cur = currentLocal()
            if (synchronized(lock) { activeWorker !== worker } || isWorkerTerminal(cur.workerPhase) || cur.availability != SessionAvailability.Open) return
            val queued = cur.queuedPrompt ?: return
            if (!canSubmitNow(cur)) return
            val sent = submitToWorker(worker, queued.prompt)
            if (sent is Result.Failure) {
                updateLocal {
                    if (activeWorker !== worker || isWorkerTerminal(it.workerPhase)) it
                    else it.copy(queuedPrompt = null, chat = it.chat.withData(it.chat.data.copy(error = it.chat.data.error ?: sent.error)))
                }
                mutableRejected.tryEmit(queued.prompt)
            }
        }
    }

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

    suspend fun open(): Result<Unit, String> = withAdmission {
        gate.withLock {
            ensureLoadedLocked().getOrElse { return@withAdmission Result.Failure(it) }
            touch()
        }
        Result.Success(Unit)
    }

    suspend fun send(prompt: ChatPrompt): Result<Unit, String> = withAdmission {
        if (prompt.text.isBlank() && prompt.images.isEmpty()) return@withAdmission Result.Failure("Enter a message or attach an image.")
        gate.withLock {
            available().getOrElse { return@withLock Result.Failure(it) }
            val cur = currentLocal()
            if (cur.pendingControlId != null || cur.scheduledCount > 0 || cur.queuedPrompt != null) {
                return@withLock Result.Failure("The conversation has queued work.")
            }
            val worker = ensureLoadedLocked().getOrElse { return@withLock Result.Failure(it) }
            if (currentLocal().workerPhase == SessionWorkerPhase.Starting) {
                val queued = QueuedSessionPrompt("pending:${UUID.randomUUID()}", prompt.copy(images = prompt.images.toList()))
                updateLocal { it.copy(queuedPrompt = queued, chat = it.chat.withData(it.chat.data.copy(error = null))) }
                touch()
                Result.Success(Unit)
            } else submitToWorker(worker, prompt)
        }
    }

    suspend fun steer(prompt: ChatPrompt): Result<Unit, String> = withAdmission {
        gate.withLock {
            available().getOrElse { return@withLock Result.Failure(it) }
            val worker = synchronized(lock) { activeWorker } ?: return@withLock Result.Failure("The conversation is not running.")
            worker.gate.withLock {
                val current = currentLocal()
                if (current.pendingControlId != null) return@withLock Result.Failure("The chat control is in progress.")
                if (current.workerPhase != SessionWorkerPhase.Active || current.chat !is ChatState.Responding ||
                    !current.chat.data.agentBusy || current.steering != null || prompt.text.isBlank() && prompt.images.isEmpty()
                ) return@withLock Result.Failure("The conversation cannot be steered now.")
                val submitted = ChatPrompt(prompt.text, prompt.images.toList())
                worker.gateway.steer(submitted).getOrElse {
                    mutableRejected.tryEmit(submitted)
                    failWorker(worker, it)
                    return@withLock Result.Failure(it)
                }
                updateLocal {
                    if (isWorkerTerminal(it.workerPhase)) it else it.copy(
                        steering = submitted,
                        chat = it.chat.withData(it.chat.data.copy(error = null)),
                    )
                }
                if (isWorkerTerminal(currentLocal().workerPhase)) Result.Failure("The conversation closed while steering.")
                else { touch(); Result.Success(Unit) }
            }
        }
    }

    suspend fun stop(): Result<Unit, String> = withAdmission {
        val worker = gate.withLock {
            available().getOrElse { return@withAdmission Result.Failure(it) }
            synchronized(lock) { activeWorker } ?: return@withAdmission Result.Failure("The conversation is not running.")
        }
        executeControl(worker, SessionControlKind.Stop)
    }

    suspend fun clear(): Result<Unit, String> = withAdmission {
        val worker = gate.withLock {
            available().getOrElse { return@withAdmission Result.Failure(it) }
            val cur = currentLocal()
            if (cur.scheduledCount > 0 || cur.queuedPrompt != null) return@withAdmission Result.Failure("The conversation has queued work.")
            ensureLoadedLocked().getOrElse { return@withAdmission Result.Failure(it) }
        }
        state.first { synchronized(lock) { activeWorker !== worker } || isWorkerTerminal(currentLocal().workerPhase) || currentLocal().workerPhase != SessionWorkerPhase.Starting }
        gate.withLock {
            available().getOrElse { return@withAdmission Result.Failure(it) }
            val cur = currentLocal()
            if (cur.scheduledCount > 0 || cur.queuedPrompt != null) return@withAdmission Result.Failure("The conversation has queued work.")
        }
        executeControl(worker, SessionControlKind.Clear)
    }

    private suspend fun executeControl(worker: Worker, kind: SessionControlKind): Result<Unit, String> {
        val controlId = gate.withLock {
            available().getOrElse { return Result.Failure(it) }
            if (synchronized(lock) { activeWorker !== worker } || isWorkerTerminal(currentLocal().workerPhase)) {
                return Result.Failure("The conversation changed.")
            }
            worker.gate.withLock {
                val current = currentLocal()
                if (synchronized(lock) { activeWorker !== worker } || isWorkerTerminal(current.workerPhase)) {
                    return Result.Failure("The conversation changed.")
                }
                if (current.pendingControlId != null) return Result.Failure("The chat control is in progress.")
                val allowed = when (kind) {
                    SessionControlKind.Stop -> current.chat is ChatState.Responding
                    SessionControlKind.Clear -> current.chat is ChatState.Ready && !current.chat.data.agentBusy && !current.chat.data.loadingHistory
                }
                if (current.workerPhase != SessionWorkerPhase.Active || !allowed) return Result.Failure("The chat control is unavailable.")
                val sent = if (kind == SessionControlKind.Stop) worker.gateway.stop() else worker.gateway.clear()
                sent.getOrElse { failWorker(worker, it); return Result.Failure(it) }
                val id = UUID.randomUUID().mostSignificantBits
                updateLocal {
                    if (isWorkerTerminal(it.workerPhase)) it else it.copy(
                        pendingControlId = id,
                        pendingControlKind = kind,
                        chat = when (kind) {
                            SessionControlKind.Stop -> ChatState.Responding(it.chat.data.copy(error = null), stopping = true)
                            SessionControlKind.Clear -> ChatState.Clearing(it.chat.data.copy(error = null))
                        },
                    )
                }
                if (isWorkerTerminal(currentLocal().workerPhase)) return Result.Failure("The conversation is closed.")
                id
            }
        }
        state.first { synchronized(lock) { activeWorker !== worker } || isWorkerTerminal(currentLocal().workerPhase) || currentLocal().pendingControlId != controlId }
        val current = currentLocal()
        if (synchronized(lock) { activeWorker !== worker } || isWorkerTerminal(current.workerPhase)) {
            return Result.Failure(current.chat.data.error ?: "The conversation is closed.")
        }
        available().getOrElse { return Result.Failure(it) }
        val response = current.lastControl?.takeIf { it.id == controlId }?.result ?: Result.Failure("The chat control is unavailable.")
        if (response is Result.Success) touch()
        return response
    }

    suspend fun loadOlder(): Result<Unit, String> = withAdmission {
        var reserved = false
        try {
            val worker = gate.withLock {
                available().getOrElse { return@withAdmission Result.Failure(it) }
                val cur = currentLocal()
                if (cur.pendingControlId != null) return@withAdmission Result.Failure("The chat control is in progress.")
                if (cur.activeScheduledId != null) return@withAdmission Result.Failure("A scheduled turn is running.")
                updateLocal { it.copy(historyRequests = it.historyRequests + 1) }
                reserved = true
                ensureLoadedLocked().getOrElse { return@withAdmission Result.Failure(it) }
            }
            state.first { synchronized(lock) { activeWorker !== worker } || isWorkerTerminal(currentLocal().workerPhase) || currentLocal().workerPhase != SessionWorkerPhase.Starting }
            gate.withLock {
                available().getOrElse { return@withLock Result.Failure(it) }
                if (synchronized(lock) { activeWorker !== worker } || currentLocal().activeScheduledId != null) {
                    return@withLock Result.Failure("The conversation changed.")
                }
                worker.gate.withLock {
                    val current = currentLocal()
                    if (synchronized(lock) { activeWorker !== worker } || current.workerPhase != SessionWorkerPhase.Active ||
                        current.chat is ChatState.Finishing || current.chat.data.loadingHistory || current.pendingControlKind != null
                    ) return@withLock Result.Failure("History is unavailable now.")
                    val cursor = current.chat.data.historyCursor
                    if (cursor == null || !current.chat.data.hasOlderMessages) return@withLock Result.Success(Unit)
                    worker.gateway.loadHistory(cursor).getOrElse { message ->
                        updateLocal { if (isWorkerTerminal(it.workerPhase)) it else it.copy(chat = it.chat.withData(it.chat.data.copy(historyError = message))) }
                        return@withLock Result.Failure(message)
                    }
                    updateLocal { if (isWorkerTerminal(it.workerPhase)) it else it.copy(chat = it.chat.withData(it.chat.data.copy(loadingHistory = true, historyError = null))) }
                    touch()
                    Result.Success(Unit)
                }
            }
        } finally {
            if (reserved) withContext(NonCancellable) {
                updateLocal { it.copy(historyRequests = (it.historyRequests - 1).coerceAtLeast(0)) }
            }
        }
    }

    suspend fun runScheduledTurn(prompt: String): Result<String?, String> = scheduledTurnGate.withLock {
        val turnId = UUID.randomUUID().mostSignificantBits
        withAdmission {
            gate.withLock {
                available().getOrElse { return@withLock Result.Failure(it) }
                if (currentLocal().unloading) return@withLock Result.Failure("The conversation is unavailable.")
                updateLocal { it.copy(scheduledCount = it.scheduledCount + 1) }
                Result.Success(Unit)
            }
        }.getOrElse { return@withLock Result.Failure(it) }
        try {
            var worker = gate.withLock {
                requireScheduledAvailable().getOrElse { return Result.Failure(it) }
                ensureLoadedLocked(ConversationOrigin.Scheduled, turnId).getOrElse { return Result.Failure(it) }
            }
            while (true) {
                state.first {
                    val c = currentLocal()
                    synchronized(lock) { activeWorker !== worker } || isWorkerTerminal(c.workerPhase) ||
                        (canSubmitNow(c) && c.pendingControlId == null && c.queuedPrompt == null && c.historyRequests == 0)
                }
                val reopened = gate.withLock {
                    requireScheduledAvailable().getOrElse { return Result.Failure(it) }
                    if (synchronized(lock) { activeWorker !== worker } || isWorkerTerminal(currentLocal().workerPhase)) {
                        return Result.Failure(currentLocal().chat.data.error ?: "The conversation stopped.")
                    }
                    if (worker.origin.displayPolicy == ConversationOrigin.Scheduled.displayPolicy) {
                        currentCoroutineContext().ensureActive()
                        updateLocal { it.copy(activeScheduledId = turnId) }
                        null
                    } else {
                        closeLoadedLocked().getOrElse { return Result.Failure(it) }
                        ensureLoadedLocked(ConversationOrigin.Scheduled, turnId).getOrElse { return Result.Failure(it) }
                    }
                } ?: break
                worker = reopened
            }
            executeControl(worker, SessionControlKind.Clear).getOrElse { return Result.Failure(it) }
            val priorCount = currentLocal().chat.data.messages.size
            gate.withLock {
                requireScheduledAvailable().getOrElse { return Result.Failure(it) }
                if (synchronized(lock) { activeWorker !== worker } || currentLocal().activeScheduledId != turnId) {
                    return Result.Failure("The conversation changed.")
                }
                currentCoroutineContext().ensureActive()
                submitToWorker(worker, ChatPrompt(prompt, emptyList()))
            }.getOrElse { return Result.Failure(it) }
            val settled = state.first { s ->
                s.chat is ChatState.Ready || s.chat is ChatState.Failed || s.availability != SessionAvailability.Open || s.unloading
            }
            if (settled.availability != SessionAvailability.Open || settled.unloading) return Result.Failure("The conversation is unavailable.")
            if (settled.chat is ChatState.Failed) return Result.Failure(settled.chat.message)
            val newMessages = settled.chat.data.messages.drop(priorCount)
            val output = newMessages.filter { it.role == ChatRole.Assistant }.joinToString("\n\n", transform = ::chatMessageText).ifBlank { null }
            Result.Success(output)
        } finally {
            withContext(NonCancellable + dispatchers.io) {
                gate.withLock {
                    if (currentLocal().activeScheduledId == turnId) {
                        closeLoadedLocked().getOrElse { publishFailure(it) }
                    }
                    updateLocal {
                        it.copy(
                            activeScheduledId = it.activeScheduledId.takeUnless { active -> active == turnId },
                            scheduledCount = (it.scheduledCount - 1).coerceAtLeast(0),
                        )
                    }
                    touch()
                }
            }
        }
    }

    private fun requireScheduledAvailable(): Result<Unit, String> {
        available().getOrElse { return Result.Failure(it) }
        if (currentLocal().unloading) return Result.Failure("The conversation is unavailable.")
        return Result.Success(Unit)
    }

    private suspend fun closeLoadedLocked(): Result<Unit, String> {
        val current = synchronized(lock) { activeWorker } ?: return Result.Success(Unit)
        val closeToken = UUID.randomUUID().toString()
        updateLocal { data -> beginClosing(data, closeToken) }
        emitDroppedFor(closeToken)
        current.gateway.close()
        withContext(NonCancellable) {
            current.runner.join()
        }
        if (synchronized(lock) { activeWorker !== current }) return Result.Success(Unit)
        val result = currentLocal().workerClosure
        if (result is Result.Failure) {
            updateLocal { it.copy(chat = it.chat.withData(it.chat.data.copy(error = it.chat.data.error ?: result.error))) }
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
