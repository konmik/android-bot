package com.zoffl.mybot.stateful.projects

import android.os.SystemClock
import com.zoffl.mybot.gateway.projects.ProjectStore
import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import com.zoffl.mybot.gateway.runtime.PiSessionGateway
import com.zoffl.mybot.gateway.runtime.SessionEvent
import com.zoffl.mybot.gateway.runtime.SessionOperation
import com.zoffl.mybot.gateway.runtime.isFatal
import com.zoffl.mybot.gateway.runtime.isSnapshot
import com.zoffl.mybot.gateway.runtime.operation
import com.zoffl.mybot.stateful.chat.ChatContent
import com.zoffl.mybot.stateful.chat.ChatControl
import com.zoffl.mybot.stateful.chat.ChatMessage
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatPrompt
import com.zoffl.mybot.stateful.chat.ChatRole
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.stateful.chat.ConversationDeviceLease
import com.zoffl.mybot.stateful.chat.ConversationDeviceLeaseState
import com.zoffl.mybot.stateful.chat.ConversationOrigin
import com.zoffl.mybot.stateful.chat.ConversationSubmission
import com.zoffl.mybot.stateful.chat.PiActivity
import com.zoffl.mybot.stateful.chat.conversationSubmission
import com.zoffl.mybot.stateful.chat.finishIn
import com.zoffl.mybot.stateful.chat.observe
import com.zoffl.mybot.stateful.chat.receive
import com.zoffl.mybot.stateful.chat.restoreDraft
import com.zoffl.mybot.stateful.chat.showIn
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.getOrElse
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

enum class SessionAvailability { Open, Suspended, Deleting, Retired }

class ScheduledTurnReservation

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
)

private sealed interface WorkerPhase {
    data object Unloaded : WorkerPhase
    data object Starting : WorkerPhase
    data object Active : WorkerPhase
    data object Closing : WorkerPhase
    data class Closed(val result: Result<Unit, String>) : WorkerPhase
}

private data class QueuedPrompt(val id: String, val prompt: ChatPrompt)

private data class SteeringSubmission(val requestId: String, val prompt: ChatPrompt)

private data class ControlOutcome(val id: String, val result: Result<Unit, String>)

private data class SessionLocalState(
    val chat: ChatState,
    val workerPhase: WorkerPhase = WorkerPhase.Unloaded,
    val queuedPrompt: QueuedPrompt? = null,
    val submission: ConversationSubmission? = null,
    val steering: SteeringSubmission? = null,
    val controlId: String? = null,
    val lastControl: ControlOutcome? = null,
    val scheduledTurns: Set<ScheduledTurnReservation> = emptySet(),
    val activeScheduled: ScheduledTurnReservation? = null,
    val historyRequests: Int = 0,
    val unloading: Boolean = false,
    val availability: SessionAvailability = SessionAvailability.Open,
    val touchedAt: Long = 0,
    val botInstructions: String? = null,
)

private val SessionLocalState.workerLoaded: Boolean
    get() = workerPhase != WorkerPhase.Unloaded

private val SessionLocalState.workerTerminal: Boolean
    get() = workerPhase == WorkerPhase.Closing || workerPhase is WorkerPhase.Closed

private fun SessionLocalState.canSubmitNow(): Boolean =
    workerPhase == WorkerPhase.Active && chat.phase == ChatPhase.Ready && !chat.agentBusy &&
        !chat.loadingHistory && chat.pendingControl == null

private fun SessionLocalState.permitsBackup(): Boolean {
    if (scheduledTurns.isNotEmpty() || historyRequests > 0 || controlId != null || queuedPrompt != null || unloading) return false
    return when (val phase = workerPhase) {
        WorkerPhase.Unloaded -> true
        WorkerPhase.Starting, WorkerPhase.Closing -> false
        is WorkerPhase.Closed -> phase.result is Result.Success
        WorkerPhase.Active -> canSubmitNow() && chat.activity == PiActivity.Idle && submission == null && steering == null
    }
}

private fun SessionLocalState.beginWorkerClosing(error: String? = null): SessionLocalState {
    if (!workerLoaded || workerTerminal) return this
    val recovered = submission?.restoreDraft(chat) ?: chat
    val recoveredPrompt = steering?.prompt ?: queuedPrompt?.prompt ?: recovered.rejectedPrompt
    val nextPhase = when {
        error != null -> ChatPhase.Failed
        recovered.phase in setOf(ChatPhase.Starting, ChatPhase.Responding, ChatPhase.Finishing) -> ChatPhase.Ready
        else -> recovered.phase
    }
    return copy(
        workerPhase = WorkerPhase.Closing,
        queuedPrompt = null,
        submission = null,
        steering = null,
        controlId = null,
        chat = recovered.copy(
            phase = nextPhase,
            error = error ?: recovered.error,
            agentBusy = false,
            loadingHistory = false,
            pendingControl = null,
            activity = PiActivity.Idle,
            requiresDeviceControlAccess = false,
            rejectedPrompt = recoveredPrompt,
        ),
    )
}

private fun SessionLocalState.afterEvent(event: SessionEvent): SessionLocalState {
    if (!workerLoaded || workerTerminal) return this
    if (event.isFatal) return beginWorkerClosing(event.error ?: "The agent session stopped.")
    val operation = event.operation
    val controlReply = operation?.control != null
    if (controlReply && (controlId != event.id || chat.pendingControl != operation.control)) return this
    val controlSucceeded = controlReply && event.success
    val observation = submission?.takeUnless { controlSucceeded }?.observe(chat, event)
    val received = observation?.chat ?: chat.receive(event)
    val settled = if (controlSucceeded) submission?.finishIn(received) ?: received else received
    val steeringReply = steering?.takeIf { operation == SessionOperation.Steer && event.id == it.requestId }
    val steered = if (steeringReply != null && !event.success) settled.copy(rejectedPrompt = steeringReply.prompt) else settled
    val controlled = if (controlReply) steered.copy(
        pendingControl = null,
        error = if (event.success && operation == SessionOperation.Clear) null else steered.error,
        rejectedPrompt = if (event.success && operation == SessionOperation.Clear) null else steered.rejectedPrompt,
    ) else steered
    val outcome = if (controlReply) {
        ControlOutcome(event.id ?: "", if (event.success) Result.Success(Unit) else Result.Failure(event.error ?: "The chat control failed."))
    } else lastControl
    return copy(
        workerPhase = if (event.isSnapshot) WorkerPhase.Active else workerPhase,
        chat = controlled,
        controlId = controlId.takeUnless { controlReply },
        lastControl = outcome,
        submission = observation?.submission?.takeUnless { it.complete },
        steering = if (steeringReply != null || controlSucceeded) null else steering,
    )
}

private data class IdleDeadline(val eligible: Boolean, val touchedAt: Long)

private data class EmptyHistoryKey(val empty: Boolean, val revision: Long)

private val ProjectSessionState.canUnloadWhenIdle: Boolean
    get() = availability == SessionAvailability.Open && loaded && !closing && !unloading && scheduled == 0 && !pending &&
        activity != ChatPhase.Starting && activity != ChatPhase.Responding && activity != ChatPhase.Finishing

private fun projectSessionState(
    location: SessionLocation,
    local: SessionLocalState,
    device: ConversationDeviceLeaseState?,
): ProjectSessionState {
    val requiresAccess = !local.workerTerminal && device?.requiresAccess == true
    var chat = local.chat.copy(cwd = location.cwd, requiresDeviceControlAccess = requiresAccess)
    local.queuedPrompt?.let { queued ->
        chat = chat.copy(messages = chat.messages + ChatMessage(ChatRole.User, buildList {
            if (queued.prompt.text.isNotEmpty()) add(ChatContent.Text(queued.prompt.text))
            addAll(queued.prompt.images.map { ChatContent.Image(it) })
        }, id = queued.id))
    }
    if (local.historyRequests > 0) chat = chat.copy(loadingHistory = true)
    val scheduled = local.scheduledTurns.size
    val closing = local.workerPhase == WorkerPhase.Closing
    val activity = when {
        closing || chat.phase == ChatPhase.Finishing -> ChatPhase.Finishing
        local.queuedPrompt != null || chat.phase == ChatPhase.Starting -> ChatPhase.Starting
        scheduled > 0 || chat.agentBusy || chat.loadingHistory ||
            chat.pendingControl != null || chat.phase == ChatPhase.Responding -> ChatPhase.Responding
        local.workerLoaded -> chat.phase
        else -> null
    }
    val hasConfirmedEmptyHistory = local.workerPhase == WorkerPhase.Active && chat.phase == ChatPhase.Ready &&
        chat.messages.isEmpty() && !chat.hasOlderMessages && !chat.loadingHistory
    return ProjectSessionState(
        id = location.id,
        cwd = location.cwd,
        chat = chat,
        activity = activity,
        scheduled = scheduled,
        pending = local.queuedPrompt != null || local.historyRequests > 0,
        loaded = local.workerLoaded,
        closing = closing,
        unloading = local.unloading,
        availability = local.availability,
        hasConfirmedEmptyHistory = hasConfirmedEmptyHistory,
        botInstructions = if (hasConfirmedEmptyHistory) local.botInstructions else null,
    )
}

@OptIn(ExperimentalCoroutinesApi::class)
class ProjectSession(
    private val host: AgentHostGateway,
    private val device: AndroidDeviceControl,
    private val store: ProjectStore,
    private val dispatcher: CoroutineDispatcher,
    private val location: SessionLocation,
) {
    private class Worker(
        val gateway: PiSessionGateway,
        val device: ConversationDeviceLease,
        val origin: ConversationOrigin,
        val gate: Mutex = Mutex(),
        val closed: CompletableDeferred<Result<Unit, String>> = CompletableDeferred(),
    )

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val gate = Mutex()
    private val backupOwner = Any()
    private val local = MutableStateFlow(SessionLocalState(ChatState(phase = ChatPhase.NotStarted, cwd = location.cwd)))
    private val activeWorker = MutableStateFlow<Worker?>(null)
    private val deviceState = activeWorker.flatMapLatest { it?.device?.state ?: flowOf(null) }
    val state: StateFlow<ProjectSessionState> = combine(local, deviceState) { own, lease -> projectSessionState(location, own, lease) }
        .stateIn(scope, SharingStarted.Eagerly, projectSessionState(location, local.value, null))

    init {
        scope.launch {
            combine(state, local) { current, own ->
                IdleDeadline(current.canUnloadWhenIdle, own.touchedAt)
            }.distinctUntilChanged().collectLatest { deadline ->
                if (deadline.eligible) {
                    delay((600_000L - (SystemClock.elapsedRealtime() - deadline.touchedAt)).coerceAtLeast(0))
                    val result = gate.withLock {
                        if (local.value.touchedAt == deadline.touchedAt && snapshot().canUnloadWhenIdle) closeLoadedLocked()
                        else null
                    }
                    result?.getOrElse { publishFailure(it) }
                }
            }
        }
        val projectFolder = location.cwd.takeIf { it.startsWith("/projects/") }
            ?.removePrefix("/projects/")?.takeIf { it.isNotEmpty() && '/' !in it }
        if (projectFolder != null) {
            scope.launch {
                state.map { EmptyHistoryKey(it.hasConfirmedEmptyHistory, it.chat.historyPageRevision) }
                    .distinctUntilChanged()
                    .collectLatest { key ->
                        local.update { if (it.botInstructions == null) it else it.copy(botInstructions = null) }
                        if (!key.empty) return@collectLatest
                        val instructions = store.readInstructions(Project("", projectFolder, location.id))
                            .getOrElse { null }?.takeUnless { it.isBlank() }
                        currentCoroutineContext().ensureActive()
                        local.update { current ->
                            if (current.chat.historyPageRevision != key.revision || !snapshot().hasConfirmedEmptyHistory) current
                            else current.copy(botInstructions = instructions)
                        }
                    }
            }
        }
    }

    private fun snapshot() = projectSessionState(location, local.value, activeWorker.value?.device?.state?.value)

    fun reserveBackup(): Boolean {
        if (!gate.tryLock(backupOwner)) return false
        if (!local.value.permitsBackup()) {
            releaseBackup()
            return false
        }
        return true
    }

    fun releaseBackup() = gate.unlock(backupOwner)

    private suspend fun <T> withAdmission(block: suspend () -> Result<T, String>): Result<T, String> = withContext(dispatcher) {
        if (gate.holdsLock(backupOwner)) Result.Failure("A project backup is being captured.") else block()
    }

    private suspend fun awaitPublished() {
        state.first { it == snapshot() }
    }

    private fun touch() {
        val now = SystemClock.elapsedRealtime()
        local.update { it.copy(touchedAt = now) }
    }

    private fun publishFailure(message: String) {
        local.update { it.copy(chat = it.chat.copy(error = message)) }
    }

    private fun available(): Result<Unit, String> =
        if (local.value.availability == SessionAvailability.Open) Result.Success(Unit) else Result.Failure("The conversation is unavailable.")

    private fun failWorker(worker: Worker, message: String) {
        local.update { if (activeWorker.value === worker) it.beginWorkerClosing(message) else it }
        worker.gateway.close()
    }

    private fun startWorker(origin: ConversationOrigin): Worker {
        val workerLocation = location.copy(origin = origin)
        val directory = if (location.cwd.startsWith("/projects/")) File(location.cwd.removePrefix("/projects/").substringBefore('/')) else null
        val gateway = PiSessionGateway(host, dispatcher)
        val lease = ConversationDeviceLease(device, workerLocation, dispatcher)
        val worker = Worker(gateway, lease, origin)
        local.update {
            it.copy(
                workerPhase = WorkerPhase.Starting,
                queuedPrompt = null,
                submission = null,
                steering = null,
                controlId = null,
                lastControl = null,
                chat = it.chat.copy(phase = ChatPhase.Starting, error = null, rejectedPrompt = null, historyCursor = null),
            )
        }
        activeWorker.value = worker
        val owner = lease.sessionOwner()
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                when (owner) {
                    is Result.Success -> {
                        gateway.start(directory, location.id, location.cwd, owner.value, lease.displayPolicy())
                        gateway.events.collect { receive(worker, it) }
                    }
                    is Result.Failure -> failWorker(worker, owner.error)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                failWorker(worker, error.message ?: "Could not read the conversation.")
            } finally {
                withContext(NonCancellable) {
                    local.update { if (activeWorker.value === worker) it.beginWorkerClosing("The conversation stopped.") else it }
                    gateway.close()
                    val closure = lease.close(gateway.awaitClosed())
                    local.update { if (activeWorker.value === worker) it.copy(workerPhase = WorkerPhase.Closed(closure)) else it }
                    worker.closed.complete(closure)
                }
            }
        }
        touch()
        return worker
    }

    private suspend fun ensureLoadedLocked(
        origin: ConversationOrigin = location.origin,
        reservation: ScheduledTurnReservation? = null,
    ): Result<Worker, String> {
        available().getOrElse { return Result.Failure(it) }
        activeWorker.value?.let { current ->
            if (!local.value.workerTerminal) return Result.Success(current)
            closeLoadedLocked().getOrElse { return Result.Failure(it) }
        }
        available().getOrElse { return Result.Failure(it) }
        currentCoroutineContext().ensureActive()
        val worker = startWorker(origin)
        if (reservation != null) local.update { it.copy(activeScheduled = reservation) }
        return Result.Success(worker)
    }

    private suspend fun receive(worker: Worker, event: SessionEvent) {
        var pendingAfterFinishing: SessionLocalState? = null
        var shouldDispatchQueued = false
        worker.gate.withLock {
            while (true) {
                if (activeWorker.value !== worker) return
                val current = local.value
                val next = current.afterEvent(event)
                if (next === current) return
                if (current.chat.phase == ChatPhase.Responding && next.chat.phase == ChatPhase.Ready && !next.workerTerminal) {
                    val finishing = next.copy(
                        controlId = current.controlId,
                        lastControl = current.lastControl,
                        chat = next.chat.copy(phase = ChatPhase.Finishing, pendingControl = current.chat.pendingControl),
                    )
                    if (local.compareAndSet(current, finishing)) {
                        pendingAfterFinishing = next
                        break
                    }
                } else if (local.compareAndSet(current, next)) {
                    if (next.workerTerminal) worker.gateway.close()
                    else if (next.canSubmitNow()) {
                        touch()
                        if (next.queuedPrompt != null && next.availability == SessionAvailability.Open) {
                            shouldDispatchQueued = true
                        }
                    }
                    break
                }
            }
        }
        pendingAfterFinishing?.let { settled ->
            when (val finished = worker.device.finish()) {
                is Result.Failure -> failWorker(worker, finished.error)
                is Result.Success -> local.update { current ->
                    if (activeWorker.value !== worker || current.workerTerminal) current
                    else current.copy(
                        workerPhase = settled.workerPhase,
                        chat = settled.chat,
                        controlId = settled.controlId,
                        lastControl = settled.lastControl,
                        submission = settled.submission,
                        steering = settled.steering,
                        touchedAt = SystemClock.elapsedRealtime(),
                    )
                }
            }
        }
        if (shouldDispatchQueued) scope.launch { dispatchQueued(worker) }
    }

    private suspend fun dispatchQueued(worker: Worker) {
        gate.withLock {
            if (activeWorker.value !== worker || local.value.workerTerminal || local.value.availability != SessionAvailability.Open) return
            val queued = local.value.queuedPrompt ?: return
            if (!local.value.canSubmitNow()) return
            val sent = submitToWorker(worker, queued.prompt)
            if (sent is Result.Failure) {
                local.update {
                    if (activeWorker.value !== worker || it.workerTerminal) it
                    else it.copy(queuedPrompt = null, chat = it.chat.copy(error = it.chat.error ?: sent.error, rejectedPrompt = queued.prompt))
                }
            }
        }
    }

    private suspend fun submitToWorker(worker: Worker, prompt: ChatPrompt): Result<Unit, String> = worker.gate.withLock {
        val current = local.value
        if (!current.canSubmitNow()) return Result.Failure("The conversation is not ready for a message.")
        worker.device.resume().getOrElse { return Result.Failure(it) }
        val submitted = ChatPrompt(prompt.text, prompt.images.toList())
        val requestId = worker.gateway.prompt(submitted).getOrElse {
            failWorker(worker, it)
            return Result.Failure(it)
        }
        val submission = conversationSubmission(requestId, current.chat, submitted)
        local.update {
            if (it.workerTerminal) it else it.copy(
                queuedPrompt = null,
                submission = submission,
                steering = null,
                chat = submission.showIn(it.chat),
            )
        }
        if (local.value.workerTerminal) Result.Failure("The conversation closed while sending.")
        else {
            touch()
            Result.Success(Unit)
        }
    }

    suspend fun open(): Result<Unit, String> = withAdmission {
        gate.withLock {
            ensureLoadedLocked().getOrElse { return@withAdmission Result.Failure(it) }
            touch()
        }
        awaitPublished()
        Result.Success(Unit)
    }

    suspend fun send(prompt: ChatPrompt): Result<Unit, String> = withAdmission {
        if (prompt.text.isBlank() && prompt.images.isEmpty()) return@withAdmission Result.Failure("Enter a message or attach an image.")
        val result = gate.withLock {
            available().getOrElse { return@withLock Result.Failure(it) }
            if (local.value.controlId != null || local.value.scheduledTurns.isNotEmpty() || local.value.queuedPrompt != null) {
                return@withLock Result.Failure("The conversation has queued work.")
            }
            val worker = ensureLoadedLocked().getOrElse { return@withLock Result.Failure(it) }
            if (local.value.workerPhase == WorkerPhase.Starting) {
                val queued = QueuedPrompt("pending:${UUID.randomUUID()}", prompt.copy(images = prompt.images.toList()))
                local.update { it.copy(queuedPrompt = queued, chat = it.chat.copy(error = null, rejectedPrompt = null)) }
                touch()
                Result.Success(Unit)
            } else {
                submitToWorker(worker, prompt)
            }
        }
        awaitPublished()
        result
    }

    suspend fun steer(prompt: ChatPrompt): Result<Unit, String> = withAdmission {
        val result = gate.withLock {
            available().getOrElse { return@withLock Result.Failure(it) }
            val worker = activeWorker.value ?: return@withLock Result.Failure("The conversation is not running.")
            worker.gate.withLock {
                val current = local.value
                if (current.controlId != null) return@withLock Result.Failure("The chat control is in progress.")
                if (current.workerPhase != WorkerPhase.Active || current.chat.phase != ChatPhase.Responding || !current.chat.agentBusy ||
                    current.chat.pendingControl != null || current.steering != null || prompt.text.isBlank() && prompt.images.isEmpty()) {
                    return@withLock Result.Failure("The conversation cannot be steered now.")
                }
                val submitted = ChatPrompt(prompt.text, prompt.images.toList())
                val requestId = worker.gateway.steer(submitted).getOrElse {
                    failWorker(worker, it)
                    return@withLock Result.Failure(it)
                }
                local.update {
                    if (it.workerTerminal) it else it.copy(
                        steering = SteeringSubmission(requestId, submitted),
                        chat = it.chat.copy(error = null, rejectedPrompt = null),
                    )
                }
                if (local.value.workerTerminal) Result.Failure("The conversation closed while steering.")
                else {
                    touch()
                    Result.Success(Unit)
                }
            }
        }
        awaitPublished()
        result
    }

    suspend fun control(action: ChatControl): Result<Unit, String> = withAdmission {
        val worker = gate.withLock {
            available().getOrElse { return@withAdmission Result.Failure(it) }
            if (action == ChatControl.Clear) {
                if (local.value.scheduledTurns.isNotEmpty() || local.value.queuedPrompt != null) {
                    return@withAdmission Result.Failure("The conversation has queued work.")
                }
                ensureLoadedLocked().getOrElse { return@withAdmission Result.Failure(it) }
            } else {
                activeWorker.value ?: return@withAdmission Result.Failure("The conversation is not running.")
            }
        }
        if (action == ChatControl.Clear) {
            local.first { activeWorker.value !== worker || it.workerTerminal || it.workerPhase != WorkerPhase.Starting }
            gate.withLock {
                available().getOrElse { return@withAdmission Result.Failure(it) }
                if (local.value.scheduledTurns.isNotEmpty() || local.value.queuedPrompt != null) {
                    return@withAdmission Result.Failure("The conversation has queued work.")
                }
            }
        }
        executeControl(worker, action)
    }

    private suspend fun executeControl(worker: Worker, action: ChatControl): Result<Unit, String> {
        val request = gate.withLock {
            available().getOrElse { return Result.Failure(it) }
            if (activeWorker.value !== worker || local.value.workerTerminal) return Result.Failure("The conversation changed.")
            worker.gate.withLock {
                val current = local.value
                if (activeWorker.value !== worker || current.workerTerminal) return Result.Failure("The conversation changed.")
                if (current.controlId != null) return Result.Failure("The chat control is in progress.")
                val allowed = when (action) {
                    ChatControl.Stop -> current.chat.phase == ChatPhase.Responding
                    ChatControl.Clear -> current.chat.phase == ChatPhase.Ready && !current.chat.agentBusy && !current.chat.loadingHistory
                }
                if (current.workerPhase != WorkerPhase.Active || current.chat.pendingControl != null || !allowed) {
                    return Result.Failure("The chat control is unavailable.")
                }
                val requestId = worker.gateway.requestControl(action).getOrElse {
                    failWorker(worker, it)
                    return Result.Failure(it)
                }
                local.update {
                    if (it.workerTerminal) it else it.copy(
                        controlId = requestId,
                        chat = it.chat.copy(pendingControl = action, error = null),
                    )
                }
                if (local.value.workerTerminal) return Result.Failure("The conversation is closed.")
                requestId
            }
        }
        awaitPublished()
        local.first { current -> activeWorker.value !== worker || current.workerTerminal || current.controlId != request }
        awaitPublished()
        val current = local.value
        if (activeWorker.value !== worker || current.workerTerminal) {
            return Result.Failure(current.chat.error ?: "The conversation is closed.")
        }
        available().getOrElse { return Result.Failure(it) }
        val response = current.lastControl?.takeIf { it.id == request }?.result
            ?: Result.Failure("The chat control is unavailable.")
        if (response is Result.Success) touch()
        return response
    }

    suspend fun loadOlder(): Result<Unit, String> = withAdmission {
        var reserved = false
        try {
            val worker = gate.withLock {
                available().getOrElse { return@withAdmission Result.Failure(it) }
                if (local.value.controlId != null) return@withAdmission Result.Failure("The chat control is in progress.")
                if (local.value.activeScheduled != null) return@withAdmission Result.Failure("A scheduled turn is running.")
                local.update { it.copy(historyRequests = it.historyRequests + 1) }
                reserved = true
                ensureLoadedLocked().getOrElse { return@withAdmission Result.Failure(it) }
            }
            local.first { activeWorker.value !== worker || it.workerTerminal || it.workerPhase != WorkerPhase.Starting }
            val result = gate.withLock {
                available().getOrElse { return@withLock Result.Failure(it) }
                if (activeWorker.value !== worker || local.value.activeScheduled != null) {
                    return@withLock Result.Failure("The conversation changed.")
                }
                worker.gate.withLock {
                    val current = local.value
                    if (activeWorker.value !== worker || current.workerPhase != WorkerPhase.Active ||
                        current.chat.phase == ChatPhase.Finishing || current.chat.loadingHistory ||
                        current.chat.pendingControl != null) {
                        return@withLock Result.Failure("History is unavailable now.")
                    }
                    val cursor = current.chat.historyCursor
                    if (cursor == null || !current.chat.hasOlderMessages) return@withLock Result.Success(Unit)
                    worker.gateway.loadHistory(cursor).getOrElse { message ->
                        local.update { if (it.workerTerminal) it else it.copy(chat = it.chat.copy(historyError = message)) }
                        return@withLock Result.Failure(message)
                    }
                    local.update { if (it.workerTerminal) it else it.copy(chat = it.chat.copy(loadingHistory = true, historyError = null)) }
                    touch()
                    Result.Success(Unit)
                }
            }
            awaitPublished()
            result
        } finally {
            if (reserved) withContext(NonCancellable) { gate.withLock { local.update { it.copy(historyRequests = it.historyRequests - 1) } } }
        }
    }

    suspend fun reserveScheduled(): Result<ScheduledTurnReservation, String> = withAdmission {
        val result = gate.withLock {
            available().getOrElse { return@withLock Result.Failure(it) }
            if (local.value.unloading) return@withLock Result.Failure("The conversation is unavailable.")
            val reservation = ScheduledTurnReservation()
            local.update { it.copy(scheduledTurns = it.scheduledTurns + reservation) }
            Result.Success(reservation)
        }
        if (result is Result.Success) awaitPublished()
        result
    }

    private fun requireScheduled(reservation: ScheduledTurnReservation): Result<Unit, String> {
        available().getOrElse { return Result.Failure(it) }
        if (reservation !in local.value.scheduledTurns || local.value.unloading) return Result.Failure("The conversation is unavailable.")
        return Result.Success(Unit)
    }

    private fun checkScheduledWorker(reservation: ScheduledTurnReservation, worker: Worker): Result<Unit, String> {
        requireScheduled(reservation).getOrElse { return Result.Failure(it) }
        if (activeWorker.value !== worker || local.value.workerTerminal) {
            return Result.Failure(local.value.chat.error ?: "The conversation stopped.")
        }
        return Result.Success(Unit)
    }

    suspend fun startScheduledTurn(reservation: ScheduledTurnReservation, prompt: String): Result<Unit, String> = withAdmission {
        var worker = gate.withLock {
            requireScheduled(reservation).getOrElse { return@withAdmission Result.Failure(it) }
            ensureLoadedLocked(ConversationOrigin.Scheduled, reservation).getOrElse { return@withAdmission Result.Failure(it) }
        }
        while (true) {
            awaitIdle(worker)
            val reopened = gate.withLock {
                checkScheduledWorker(reservation, worker).getOrElse { return@withAdmission Result.Failure(it) }
                if (worker.origin.displayPolicy == ConversationOrigin.Scheduled.displayPolicy) {
                    currentCoroutineContext().ensureActive()
                    local.update { it.copy(activeScheduled = reservation) }
                    null
                } else {
                    closeLoadedLocked().getOrElse { return@withAdmission Result.Failure(it) }
                    ensureLoadedLocked(ConversationOrigin.Scheduled, reservation).getOrElse { return@withAdmission Result.Failure(it) }
                }
            } ?: break
            worker = reopened
        }
        executeControl(worker, ChatControl.Clear).getOrElse { return@withAdmission Result.Failure(it) }
        val sent = gate.withLock {
            requireScheduled(reservation).getOrElse { return@withLock Result.Failure(it) }
            if (activeWorker.value !== worker || local.value.activeScheduled !== reservation) {
                return@withLock Result.Failure("The conversation changed.")
            }
            currentCoroutineContext().ensureActive()
            submitToWorker(worker, ChatPrompt(prompt, emptyList()))
        }
        awaitPublished()
        sent
    }

    suspend fun finishScheduled(reservation: ScheduledTurnReservation): Result<Unit, String> = withContext(NonCancellable + dispatcher) {
        val failure = gate.withLock {
            var closeFailure: String? = null
            if (local.value.activeScheduled === reservation) {
                closeLoadedLocked().getOrElse { message ->
                    publishFailure(message)
                    closeFailure = message
                }
            }
            local.update {
                it.copy(
                    activeScheduled = it.activeScheduled.takeUnless { active -> active === reservation },
                    scheduledTurns = it.scheduledTurns - reservation,
                )
            }
            touch()
            closeFailure
        }
        awaitPublished()
        failure?.let { Result.Failure(it) } ?: Result.Success(Unit)
    }

    private suspend fun awaitIdle(worker: Worker) {
        local.first { current ->
            activeWorker.value !== worker || current.workerTerminal ||
                current.canSubmitNow() && current.controlId == null &&
                current.queuedPrompt == null && current.historyRequests == 0
        }
    }

    private suspend fun closeLoadedLocked(): Result<Unit, String> = withContext(NonCancellable) {
        val current = activeWorker.value ?: return@withContext Result.Success(Unit)
        local.update { it.beginWorkerClosing() }
        current.gateway.close()
        val result = current.closed.await()
        if (activeWorker.value !== current) return@withContext result
        if (result is Result.Failure) {
            local.update { it.copy(chat = it.chat.copy(error = it.chat.error ?: result.error)) }
            return@withContext result
        }
        activeWorker.value = null
        local.update { it.copy(workerPhase = WorkerPhase.Unloaded) }
        result
    }

    suspend fun markDeleting() = gate.withLock {
        if (local.value.availability != SessionAvailability.Retired) local.update { it.copy(availability = SessionAvailability.Deleting) }
    }

    suspend fun restore() = gate.withLock {
        if (local.value.availability == SessionAvailability.Deleting) local.update { it.copy(availability = SessionAvailability.Open) }
    }

    suspend fun suspendAdmission() = gate.withLock {
        if (local.value.availability == SessionAvailability.Open) local.update { it.copy(availability = SessionAvailability.Suspended) }
    }

    suspend fun resumeAdmission() = gate.withLock {
        if (local.value.availability == SessionAvailability.Suspended) local.update { it.copy(availability = SessionAvailability.Open) }
    }

    suspend fun unload(): Result<Unit, String> = withContext(NonCancellable + dispatcher) {
        local.update { it.copy(unloading = true) }
        try {
            local.first { it.scheduledTurns.isEmpty() }
            gate.withLock { closeLoadedLocked() }
        } finally {
            local.update { it.copy(unloading = false) }
        }
    }

    suspend fun retire(): Result<Unit, String> {
        gate.withLock { local.update { it.copy(availability = SessionAvailability.Retired) } }
        val result = unload()
        state.first { it.availability == SessionAvailability.Retired && (result is Result.Failure || !it.loaded && !it.closing) }
        scope.cancel()
        return result
    }
}
