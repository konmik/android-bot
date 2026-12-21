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
import com.zoffl.mybot.stateful.chat.SubmissionObservation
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

private data class ControlEventInfo(val kind: SessionControlKind, val accepted: Boolean, val error: String?)

private data class ReceiveTransition(val next: ProjectSessionDetails, val rejectedToEmit: ChatPrompt?)

private data class ReceiveStepEffect(
    val settledAfterFinishing: ProjectSessionDetails? = null,
    val shouldDispatchQueued: Boolean = false,
    val rejectedToEmit: ChatPrompt? = null,
)

private fun isWorkerLoaded(phase: SessionWorkerPhase) = phase != SessionWorkerPhase.Unloaded
private fun isWorkerTerminal(phase: SessionWorkerPhase) = phase == SessionWorkerPhase.Closing || phase == SessionWorkerPhase.Closed
private fun isWorkerRunning(phase: SessionWorkerPhase) = isWorkerLoaded(phase) && !isWorkerTerminal(phase)

private fun projectFolderFromCwd(cwd: String): String? {
    if (!cwd.startsWith("/projects/")) return null
    val name = cwd.removePrefix("/projects/")
    return if (name.isNotEmpty() && '/' !in name) name else null
}

private fun isBlankPrompt(prompt: ChatPrompt): Boolean =
    prompt.text.isBlank() && prompt.images.isEmpty()

private fun isChatReadyForSubmission(chat: ChatState): Boolean =
    chat is ChatState.Ready && !isChatDataBusy(chat.data)

private fun isWorkerAvailableForSubmission(d: ProjectSessionDetails): Boolean =
    d.workerPhase == SessionWorkerPhase.Active && d.pendingControlKind == null

private fun canSubmitNow(d: ProjectSessionDetails): Boolean {
    if (!isWorkerAvailableForSubmission(d)) return false
    return isChatReadyForSubmission(d.chat)
}

private fun hasActiveRequests(d: ProjectSessionDetails): Boolean =
    d.scheduledCount > 0 || d.historyRequests > 0

private fun hasQueuedWork(d: ProjectSessionDetails): Boolean =
    d.pendingControlId != null || d.queuedPrompt != null

private fun hasPendingSessionWork(d: ProjectSessionDetails): Boolean =
    hasActiveRequests(d) || hasQueuedWork(d)

private fun hasBlockingBackupState(d: ProjectSessionDetails): Boolean =
    d.backupHeld || d.unloading || hasPendingSessionWork(d)

private fun hasNoPendingMessages(d: ProjectSessionDetails): Boolean =
    d.submission == null && d.steering == null

private fun isActiveIdleForBackup(d: ProjectSessionDetails): Boolean =
    canSubmitNow(d) && d.chat.data.activity == PiActivity.Idle && hasNoPendingMessages(d)

private fun permitsBackupForPhase(d: ProjectSessionDetails): Boolean {
    if (d.workerPhase == SessionWorkerPhase.Unloaded) return true
    if (d.workerPhase == SessionWorkerPhase.Closed) return d.workerClosure is Result.Success
    if (d.workerPhase == SessionWorkerPhase.Active) return isActiveIdleForBackup(d)
    return false
}

private fun permitsBackup(d: ProjectSessionDetails): Boolean =
    !hasBlockingBackupState(d) && permitsBackupForPhase(d)

private fun isLoadedAndOpen(s: ProjectSessionState): Boolean =
    s.availability == SessionAvailability.Open && s.loaded && !s.closing

private fun hasNoIdleBlockers(s: ProjectSessionState): Boolean =
    !s.unloading && s.scheduled == 0 && !s.pending

private fun isIdleActivity(activity: ChatPhase?): Boolean =
    activity != ChatPhase.Starting && activity != ChatPhase.Responding && activity != ChatPhase.Finishing

private fun canUnloadWhenIdle(s: ProjectSessionState): Boolean =
    isLoadedAndOpen(s) && hasNoIdleBlockers(s) && isIdleActivity(s.activity)

private fun projectState(location: SessionLocation, local: ProjectSessionDetails): ProjectSessionState {
    val chat = deriveProjectChat(location, local)
    val closing = local.workerPhase == SessionWorkerPhase.Closing
    val emptyHistory = hasConfirmedEmptyHistory(local.workerPhase, chat)
    return ProjectSessionState(
        id = location.id,
        cwd = location.cwd,
        chat = chat,
        activity = deriveSessionActivity(local, chat, closing),
        scheduled = local.scheduledCount,
        pending = hasPendingOverlay(local),
        loaded = isWorkerLoaded(local.workerPhase),
        closing = closing,
        unloading = local.unloading,
        availability = local.availability,
        hasConfirmedEmptyHistory = emptyHistory,
        botInstructions = if (emptyHistory) local.botInstructions else null,
        details = local,
    )
}

private fun deriveProjectChat(location: SessionLocation, local: ProjectSessionDetails): ChatState {
    val requiresAccess = !isWorkerTerminal(local.workerPhase) && local.requiresDeviceAccess
    val base = local.chat.withData(local.chat.data.copy(cwd = location.cwd, requiresDeviceControlAccess = requiresAccess))
    val withQueued = appendQueuedPrompt(base, local.queuedPrompt)
    return applyHistoryLoading(withQueued, local.historyRequests)
}

private fun appendQueuedPrompt(chat: ChatState, queued: QueuedSessionPrompt?): ChatState {
    if (queued == null) return chat
    val message = queuedChatMessage(queued)
    return chat.withData(chat.data.copy(messages = chat.data.messages + message))
}

private fun queuedChatMessage(queued: QueuedSessionPrompt): ChatMessage {
    val content = mutableListOf<ChatContent>()
    if (queued.prompt.text.isNotEmpty()) content.add(ChatContent.Text(queued.prompt.text))
    for (image in queued.prompt.images) content.add(ChatContent.Image(image))
    return ChatMessage(ChatRole.User, content, id = queued.id)
}

private fun applyHistoryLoading(chat: ChatState, historyRequests: Int): ChatState =
    if (historyRequests > 0) chat.withData(chat.data.copy(loadingHistory = true)) else chat

private fun hasPendingOverlay(local: ProjectSessionDetails): Boolean =
    local.queuedPrompt != null || local.historyRequests > 0

private fun isFinishingActivity(closing: Boolean, phase: ChatPhase): Boolean =
    closing || phase == ChatPhase.Finishing

private fun isStartingActivity(local: ProjectSessionDetails, phase: ChatPhase): Boolean =
    local.queuedPrompt != null || phase == ChatPhase.Starting

private fun isChatDataBusy(data: ChatConversationData): Boolean =
    data.agentBusy || data.loadingHistory

private fun hasSessionRespondingWork(local: ProjectSessionDetails): Boolean =
    local.scheduledCount > 0 || local.pendingControlKind != null

private fun isRespondingActivity(local: ProjectSessionDetails, chat: ChatState, phase: ChatPhase): Boolean =
    isChatDataBusy(chat.data) || hasSessionRespondingWork(local) || phase == ChatPhase.Responding

private fun nonFinishingActivity(local: ProjectSessionDetails, chat: ChatState, phase: ChatPhase): ChatPhase? = when {
    isStartingActivity(local, phase) -> ChatPhase.Starting
    isRespondingActivity(local, chat, phase) -> ChatPhase.Responding
    isWorkerLoaded(local.workerPhase) -> phase
    else -> null
}

private fun deriveSessionActivity(local: ProjectSessionDetails, chat: ChatState, closing: Boolean): ChatPhase? {
    val phase = chatPhaseOf(chat)
    return if (isFinishingActivity(closing, phase)) ChatPhase.Finishing else nonFinishingActivity(local, chat, phase)
}

private fun isHistoryConfirmedEmpty(data: ChatConversationData): Boolean =
    data.messages.isEmpty() && !data.hasOlderMessages && !data.loadingHistory

private fun hasConfirmedEmptyHistory(workerPhase: SessionWorkerPhase, chat: ChatState): Boolean =
    workerPhase == SessionWorkerPhase.Active && chat is ChatState.Ready && isHistoryConfirmedEmpty(chat.data)

private fun recoverClosingChat(data: ProjectSessionDetails): ChatState {
    val submission = data.submission
    return if (submission != null) submission.restoreDraft(data.chat) else data.chat
}

private fun unacceptedSubmissionPrompt(submission: ConversationSubmission?): ChatPrompt? =
    if (submission != null && !submission.accepted) submission.prompt else null

private fun droppedPromptOnClose(data: ProjectSessionDetails): ChatPrompt? {
    if (data.steering != null) return data.steering
    val queued = data.queuedPrompt
    if (queued != null) return queued.prompt
    return unacceptedSubmissionPrompt(data.submission)
}

private fun closingChatData(current: ChatConversationData, error: String?): ChatConversationData = current.copy(
    error = error ?: current.error,
    agentBusy = false,
    loadingHistory = false,
    activity = PiActivity.Idle,
    requiresDeviceControlAccess = false,
)

private fun isActiveTransientChatState(chat: ChatState): Boolean =
    chat is ChatState.Starting || chat is ChatState.Responding

private fun isClosingTransientChatState(chat: ChatState): Boolean =
    chat is ChatState.Clearing || chat is ChatState.Finishing

private fun isTransientChatState(chat: ChatState): Boolean =
    isActiveTransientChatState(chat) || isClosingTransientChatState(chat)

private fun closingChatState(recoveredChat: ChatState, baseData: ChatConversationData, error: String?): ChatState = when {
    error != null -> ChatState.Failed(baseData, error)
    isTransientChatState(recoveredChat) -> ChatState.Ready(baseData)
    else -> recoveredChat.withData(baseData)
}

private fun controlEventInfo(event: PiSessionEvent): ControlEventInfo? = when (event) {
    is PiSessionEvent.StopReply -> ControlEventInfo(SessionControlKind.Stop, event.accepted, event.error)
    is PiSessionEvent.ClearReply -> ControlEventInfo(SessionControlKind.Clear, event.accepted, event.error)
    else -> null
}

private fun observeSubmission(
    current: ProjectSessionDetails,
    event: PiSessionEvent,
    controlAccepted: Boolean,
): SubmissionObservation? {
    val submission = current.submission
    if (submission == null || controlAccepted) return null
    return submission.observe(current.chat, event)
}

private fun finishSubmissionIfAccepted(
    submission: ConversationSubmission?,
    received: ChatState,
    controlAccepted: Boolean,
): ChatState = if (controlAccepted && submission != null) submission.finishIn(received) else received

private fun clearErrorIfCleared(settled: ChatState, control: ControlEventInfo?): ChatState =
    if (control != null && control.kind == SessionControlKind.Clear && control.accepted) {
        settled.withData(settled.data.copy(error = null))
    } else settled

private fun controlResult(control: ControlEventInfo): Result<Unit, String> =
    if (control.accepted) Result.Success(Unit) else Result.Failure(control.error ?: "The chat control failed.")

private fun controlOutcomeFor(current: ProjectSessionDetails, control: ControlEventInfo?): SessionControlResult? {
    if (control == null) return current.lastControl
    return SessionControlResult(current.pendingControlId ?: 0L, controlResult(control))
}

private fun nextWorkerPhase(current: SessionWorkerPhase, event: PiSessionEvent): SessionWorkerPhase =
    if (event is PiSessionEvent.Snapshot) SessionWorkerPhase.Active else current

private fun nextSubmission(observation: SubmissionObservation?): ConversationSubmission? {
    val submission = if (observation != null) observation.submission else null
    return if (submission != null && !submission.complete) submission else null
}

private fun nextSteering(current: ChatPrompt?, event: PiSessionEvent, controlAccepted: Boolean): ChatPrompt? =
    if (event is PiSessionEvent.SteerReply || controlAccepted) null else current

private fun isRejectedSteer(event: PiSessionEvent, steering: ChatPrompt?): Boolean =
    event is PiSessionEvent.SteerReply && !event.accepted && steering != null

private fun rejectedSubmissionPrompt(current: ProjectSessionDetails, observation: SubmissionObservation?): ChatPrompt? {
    val submission = current.submission
    return if (observation != null && observation.rejected && submission != null) submission.prompt else null
}

private fun rejectedPromptForEvent(
    current: ProjectSessionDetails,
    event: PiSessionEvent,
    observation: SubmissionObservation?,
): ChatPrompt? {
    if (isRejectedSteer(event, current.steering)) return current.steering
    return rejectedSubmissionPrompt(current, observation)
}

private fun nextSessionDetails(
    current: ProjectSessionDetails,
    event: PiSessionEvent,
    control: ControlEventInfo?,
    controlAccepted: Boolean,
    observation: SubmissionObservation?,
    controlledChat: ChatState,
): ProjectSessionDetails = current.copy(
    workerPhase = nextWorkerPhase(current.workerPhase, event),
    chat = controlledChat,
    pendingControlId = if (control != null) null else current.pendingControlId,
    pendingControlKind = if (control != null) null else current.pendingControlKind,
    lastControl = controlOutcomeFor(current, control),
    submission = nextSubmission(observation),
    steering = nextSteering(current.steering, event, controlAccepted),
)

private fun computeReceiveTransition(
    current: ProjectSessionDetails,
    event: PiSessionEvent,
    control: ControlEventInfo?,
): ReceiveTransition {
    val controlAccepted = control != null && control.accepted
    val observation = observeSubmission(current, event, controlAccepted)
    val received = if (observation != null) observation.chat else current.chat.receive(event)
    val settled = finishSubmissionIfAccepted(current.submission, received, controlAccepted)
    val controlledChat = clearErrorIfCleared(settled, control)
    val next = nextSessionDetails(current, event, control, controlAccepted, observation, controlledChat)
    return ReceiveTransition(next, rejectedPromptForEvent(current, event, observation))
}

private fun shouldFinishDeviceTurn(current: ProjectSessionDetails, next: ProjectSessionDetails): Boolean =
    current.chat is ChatState.Responding && next.chat is ChatState.Ready && !isWorkerTerminal(next.workerPhase)

private fun finishingDetails(current: ProjectSessionDetails, next: ProjectSessionDetails): ProjectSessionDetails =
    next.copy(
        pendingControlId = current.pendingControlId,
        pendingControlKind = current.pendingControlKind,
        lastControl = current.lastControl,
        chat = ChatState.Finishing(next.chat.data),
    )

private fun assistantOutputAfter(messages: List<ChatMessage>, priorCount: Int): String? {
    val texts = mutableListOf<String>()
    for (index in priorCount until messages.size) {
        val message = messages[index]
        if (message.role == ChatRole.Assistant) texts.add(chatMessageText(message))
    }
    val joined = texts.joinToString("\n\n")
    return if (joined.isBlank()) null else joined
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
    private val projectFolder = projectFolderFromCwd(location.cwd)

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
        delay(600_000L)
        val result = gate.withLock { closeIfStillIdleLocked(rev) }
        if (result is Result.Failure) publishFailure(result.error)
    }

    private fun isStillIdleAtRevision(current: ProjectSessionState, rev: Long): Boolean {
        if (current.details.idleRevision != rev) return false
        return canUnloadWhenIdle(current)
    }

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
            stateful.update { projectState(location, details.copy(instructionsRevision = rev, botInstructions = null)) }
            instructionsJob?.cancel()
            instructionsJob = scope.launch { loadInstructionsForRevision(folder, rev) }
        }
    }

    private suspend fun loadInstructionsForRevision(folder: String, rev: Long) {
        val text = nonBlankInstruction(store.readInstructions(folder))
        currentCoroutineContext().ensureActive()
        updateLocal { current -> applyLoadedInstructions(current, rev, text) }
    }

    private fun nonBlankInstruction(result: Result<String?, String>): String? {
        if (result !is Result.Success) return null
        val text = result.value
        return if (text != null && text.isNotBlank()) text else null
    }

    private fun applyLoadedInstructions(current: ProjectSessionDetails, rev: Long, text: String?): ProjectSessionDetails =
        if (current.instructionsRevision == rev && current.chat.data.historyPageRevision == rev) {
            current.copy(botInstructions = text)
        } else current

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
        if (!isWorkerRunning(data.workerPhase)) return data
        val recoveredChat = recoverClosingChat(data)
        val dropped = droppedPromptOnClose(data)
        val baseData = closingChatData(recoveredChat.data, error)
        val nextChat = closingChatState(recoveredChat, baseData, error)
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
            .collect { receive(worker, it) }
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
        if (activeWorker !== worker) current else beginClosing(current, closeToken, "The conversation stopped.")

    private fun cancelDeviceObserver(worker: Worker) {
        val observer = worker.deviceObserver
        if (observer != null) observer.cancel()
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

    private fun isCurrentWorker(worker: Worker): Boolean = synchronized(lock) { activeWorker === worker }

    private fun isWorkerChangedOrTerminal(worker: Worker, phase: SessionWorkerPhase): Boolean =
        !isCurrentWorker(worker) || isWorkerTerminal(phase)

    private fun isRunningCurrentWorker(worker: Worker, phase: SessionWorkerPhase): Boolean =
        isCurrentWorker(worker) && isWorkerRunning(phase)

    private suspend fun receive(worker: Worker, event: PiSessionEvent) {
        val effect = worker.gate.withLock { receiveLocked(worker, event) }
        applyReceiveEffect(worker, effect)
    }

    private fun receiveLocked(worker: Worker, event: PiSessionEvent): ReceiveStepEffect {
        val current = currentLocal()
        if (!isRunningCurrentWorker(worker, current.workerPhase)) return ReceiveStepEffect()
        if (event is PiSessionEvent.Fatal) {
            failWorker(worker, event.error)
            return ReceiveStepEffect()
        }
        return receiveNonFatalLocked(worker, current, event)
    }

    private fun receiveNonFatalLocked(
        worker: Worker,
        current: ProjectSessionDetails,
        event: PiSessionEvent,
    ): ReceiveStepEffect {
        val control = controlEventInfo(event)
        if (control != null && current.pendingControlKind != control.kind) return ReceiveStepEffect()
        val transition = computeReceiveTransition(current, event, control)
        return commitReceiveTransition(worker, current, transition)
    }

    private fun commitReceiveTransition(
        worker: Worker,
        current: ProjectSessionDetails,
        transition: ReceiveTransition,
    ): ReceiveStepEffect {
        val next = transition.next
        if (shouldFinishDeviceTurn(current, next)) {
            updateLocal { finishingDetails(current, next) }
            return ReceiveStepEffect(settledAfterFinishing = next, rejectedToEmit = transition.rejectedToEmit)
        }
        return commitImmediateTransition(worker, next, transition.rejectedToEmit)
    }

    private fun commitImmediateTransition(
        worker: Worker,
        next: ProjectSessionDetails,
        rejectedToEmit: ChatPrompt?,
    ): ReceiveStepEffect {
        updateLocal { next }
        if (isWorkerTerminal(next.workerPhase)) {
            worker.gateway.close()
            return ReceiveStepEffect(rejectedToEmit = rejectedToEmit)
        }
        val shouldDispatch = handleReadyTransition(next)
        return ReceiveStepEffect(shouldDispatchQueued = shouldDispatch, rejectedToEmit = rejectedToEmit)
    }

    private fun handleReadyTransition(next: ProjectSessionDetails): Boolean {
        if (!canSubmitNow(next)) return false
        touch()
        return next.queuedPrompt != null && next.availability == SessionAvailability.Open
    }

    private fun emitRejectedPrompt(prompt: ChatPrompt?) {
        if (prompt != null) mutableRejected.tryEmit(prompt)
    }

    private suspend fun applyReceiveEffect(worker: Worker, effect: ReceiveStepEffect) {
        emitRejectedPrompt(effect.rejectedToEmit)
        val settled = effect.settledAfterFinishing
        if (settled != null) finishDeviceAfterTurn(worker, settled)
        if (effect.shouldDispatchQueued) scope.launch { dispatchQueued(worker) }
    }

    private suspend fun finishDeviceAfterTurn(worker: Worker, settled: ProjectSessionDetails) {
        when (val finished = worker.device.finish()) {
            is Result.Failure -> failWorker(worker, finished.error)
            is Result.Success -> applySettledAfterFinishing(worker, settled)
        }
    }

    private fun applySettledAfterFinishing(worker: Worker, settled: ProjectSessionDetails) {
        updateLocal { current -> mergeSettledDetails(worker, current, settled) }
        touch()
    }

    private fun mergeSettledDetails(
        worker: Worker,
        current: ProjectSessionDetails,
        settled: ProjectSessionDetails,
    ): ProjectSessionDetails =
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

    private suspend fun dispatchQueued(worker: Worker) {
        gate.withLock { dispatchQueuedLocked(worker) }
    }

    private suspend fun dispatchQueuedLocked(worker: Worker) {
        val queued = readyQueuedPrompt(worker, currentLocal()) ?: return
        val sent = submitToWorker(worker, queued.prompt)
        if (sent is Result.Failure) failQueuedDispatch(worker, queued.prompt, sent.error)
    }

    private fun readyQueuedPrompt(worker: Worker, cur: ProjectSessionDetails): QueuedSessionPrompt? {
        if (!isOpenCurrentWorker(worker, cur)) return null
        return if (canSubmitNow(cur)) cur.queuedPrompt else null
    }

    private fun isOpenCurrentWorker(worker: Worker, cur: ProjectSessionDetails): Boolean =
        isCurrentWorker(worker) && !isWorkerTerminal(cur.workerPhase) && cur.availability == SessionAvailability.Open

    private fun failQueuedDispatch(worker: Worker, prompt: ChatPrompt, error: String) {
        updateLocal { current -> clearQueuedOnFailure(worker, current, error) }
        mutableRejected.tryEmit(prompt)
    }

    private fun clearQueuedOnFailure(worker: Worker, current: ProjectSessionDetails, error: String): ProjectSessionDetails {
        if (activeWorker !== worker) return current
        return clearQueuedIfNotTerminal(current, error)
    }

    private fun clearQueuedIfNotTerminal(current: ProjectSessionDetails, error: String): ProjectSessionDetails {
        if (isWorkerTerminal(current.workerPhase)) return current
        return clearQueuedPromptWithError(current, error)
    }

    private fun clearQueuedPromptWithError(current: ProjectSessionDetails, error: String): ProjectSessionDetails {
        val nextError = current.chat.data.error ?: error
        return current.copy(queuedPrompt = null, chat = current.chat.withData(current.chat.data.copy(error = nextError)))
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

    suspend fun send(prompt: ChatPrompt): Result<Unit, String> = withAdmission { sendAdmitted(prompt) }

    private suspend fun sendAdmitted(prompt: ChatPrompt): Result<Unit, String> {
        if (isBlankPrompt(prompt)) return Result.Failure("Enter a message or attach an image.")
        return gate.withLock { sendLocked(prompt) }
    }

    private suspend fun sendLocked(prompt: ChatPrompt): Result<Unit, String> {
        val ready = requireCanQueuePrompt()
        if (ready is Result.Failure) return ready
        return loadAndSendLocked(prompt)
    }

    private suspend fun loadAndSendLocked(prompt: ChatPrompt): Result<Unit, String> =
        when (val loaded = ensureLoadedLocked()) {
            is Result.Failure -> loaded
            is Result.Success -> sendToLoadedWorker(loaded.value, prompt)
        }

    private fun requireCanQueuePrompt(): Result<Unit, String> {
        val avail = available()
        if (avail is Result.Failure) return avail
        return if (hasQueuedPromptBlocker(currentLocal())) Result.Failure("The conversation has queued work.") else Result.Success(Unit)
    }

    private fun hasQueuedPromptBlocker(cur: ProjectSessionDetails): Boolean =
        cur.pendingControlId != null || cur.scheduledCount > 0 || cur.queuedPrompt != null

    private suspend fun sendToLoadedWorker(worker: Worker, prompt: ChatPrompt): Result<Unit, String> {
        if (currentLocal().workerPhase == SessionWorkerPhase.Starting) {
            queueStartingPrompt(prompt)
            return Result.Success(Unit)
        }
        return submitToWorker(worker, prompt)
    }

    private fun queueStartingPrompt(prompt: ChatPrompt) {
        val queued = QueuedSessionPrompt("pending:${UUID.randomUUID()}", prompt.copy(images = prompt.images.toList()))
        updateLocal { it.copy(queuedPrompt = queued, chat = it.chat.withData(it.chat.data.copy(error = null))) }
        touch()
    }

    suspend fun steer(prompt: ChatPrompt): Result<Unit, String> = withAdmission {
        gate.withLock { steerLocked(prompt) }
    }

    private suspend fun steerLocked(prompt: ChatPrompt): Result<Unit, String> {
        val avail = available()
        if (avail is Result.Failure) return avail
        val worker = currentActiveWorker() ?: return Result.Failure("The conversation is not running.")
        return worker.gate.withLock { steerWorkerLocked(worker, prompt) }
    }

    private suspend fun steerWorkerLocked(worker: Worker, prompt: ChatPrompt): Result<Unit, String> {
        val ready = validateSteerState(currentLocal(), prompt)
        if (ready is Result.Failure) return ready
        return sendSteerToGateway(worker, ChatPrompt(prompt.text, prompt.images.toList()))
    }

    private fun validateSteerState(current: ProjectSessionDetails, prompt: ChatPrompt): Result<Unit, String> {
        if (current.pendingControlId != null) return Result.Failure("The chat control is in progress.")
        if (!canSteerNow(current, prompt)) return Result.Failure("The conversation cannot be steered now.")
        return Result.Success(Unit)
    }

    private fun canSteerNow(current: ProjectSessionDetails, prompt: ChatPrompt): Boolean =
        isActiveBusyResponding(current) && current.steering == null && !isBlankPrompt(prompt)

    private fun isActiveBusyResponding(current: ProjectSessionDetails): Boolean =
        current.workerPhase == SessionWorkerPhase.Active && current.chat is ChatState.Responding && current.chat.data.agentBusy

    private suspend fun sendSteerToGateway(worker: Worker, submitted: ChatPrompt): Result<Unit, String> =
        when (val sent = worker.gateway.steer(submitted)) {
            is Result.Failure -> {
                mutableRejected.tryEmit(submitted)
                failWorker(worker, sent.error)
                sent
            }
            is Result.Success -> commitSteerSubmission(submitted)
        }

    private fun commitSteerSubmission(submitted: ChatPrompt): Result<Unit, String> {
        updateLocal { current -> applySteeringState(current, submitted) }
        if (isWorkerTerminal(currentLocal().workerPhase)) return Result.Failure("The conversation closed while steering.")
        touch()
        return Result.Success(Unit)
    }

    private fun applySteeringState(current: ProjectSessionDetails, submitted: ChatPrompt): ProjectSessionDetails =
        if (isWorkerTerminal(current.workerPhase)) current else current.copy(
            steering = submitted,
            chat = current.chat.withData(current.chat.data.copy(error = null)),
        )

    suspend fun stop(): Result<Unit, String> = withAdmission {
        val worker = gate.withLock {
            available().getOrElse { return@withAdmission Result.Failure(it) }
            synchronized(lock) { activeWorker } ?: return@withAdmission Result.Failure("The conversation is not running.")
        }
        executeControl(worker, SessionControlKind.Stop)
    }

    suspend fun clear(): Result<Unit, String> = withAdmission { clearAdmitted() }

    private suspend fun clearAdmitted(): Result<Unit, String> {
        val loaded = gate.withLock { prepareClearWorkerLocked() }
        if (loaded is Result.Failure) return loaded
        return awaitAndExecuteClear((loaded as Result.Success).value)
    }

    private suspend fun prepareClearWorkerLocked(): Result<Worker, String> {
        val ready = validateCanClearLocked()
        if (ready is Result.Failure) return ready
        return ensureLoadedLocked()
    }

    private suspend fun awaitAndExecuteClear(worker: Worker): Result<Unit, String> {
        state.first { isWorkerPastStarting(worker) }
        val ready = gate.withLock { validateCanClearLocked() }
        if (ready is Result.Failure) return ready
        return executeControl(worker, SessionControlKind.Clear)
    }

    private fun validateCanClearLocked(): Result<Unit, String> {
        val avail = available()
        if (avail is Result.Failure) return avail
        return checkNoQueuedWorkForClear(currentLocal())
    }

    private fun checkNoQueuedWorkForClear(cur: ProjectSessionDetails): Result<Unit, String> =
        if (hasScheduledOrQueuedPrompt(cur)) Result.Failure("The conversation has queued work.") else Result.Success(Unit)

    private fun hasScheduledOrQueuedPrompt(cur: ProjectSessionDetails): Boolean =
        if (cur.scheduledCount > 0) true else hasQueuedPrompt(cur)

    private fun hasQueuedPrompt(cur: ProjectSessionDetails): Boolean =
        cur.queuedPrompt != null

    private suspend fun executeControl(worker: Worker, kind: SessionControlKind): Result<Unit, String> =
        when (val started = startControl(worker, kind)) {
            is Result.Failure -> started
            is Result.Success -> awaitControlCompletion(worker, started.value)
        }

    private suspend fun startControl(worker: Worker, kind: SessionControlKind): Result<Long, String> =
        gate.withLock { startControlLocked(worker, kind) }

    private suspend fun startControlLocked(worker: Worker, kind: SessionControlKind): Result<Long, String> {
        val ready = validateControlWorker(worker)
        if (ready is Result.Failure) return ready
        return worker.gate.withLock { startControlOnWorkerLocked(worker, kind) }
    }

    private fun validateControlWorker(worker: Worker): Result<Unit, String> {
        val avail = available()
        if (avail is Result.Failure) return avail
        if (isWorkerChangedOrTerminal(worker, currentLocal().workerPhase)) return Result.Failure("The conversation changed.")
        return Result.Success(Unit)
    }

    private suspend fun startControlOnWorkerLocked(worker: Worker, kind: SessionControlKind): Result<Long, String> {
        val valid = validateControlOnWorker(worker, currentLocal(), kind)
        if (valid is Result.Failure) return valid
        return dispatchControlCommand(worker, kind)
    }

    private fun validateControlOnWorker(worker: Worker, current: ProjectSessionDetails, kind: SessionControlKind): Result<Unit, String> {
        if (isWorkerChangedOrTerminal(worker, current.workerPhase)) return Result.Failure("The conversation changed.")
        if (current.pendingControlId != null) return Result.Failure("The chat control is in progress.")
        if (!isControlAllowed(current, kind)) return Result.Failure("The chat control is unavailable.")
        return Result.Success(Unit)
    }

    private fun isControlAllowed(current: ProjectSessionDetails, kind: SessionControlKind): Boolean {
        if (current.workerPhase != SessionWorkerPhase.Active) return false
        return if (kind == SessionControlKind.Stop) current.chat is ChatState.Responding
        else isClearAllowed(current.chat)
    }

    private fun isClearAllowed(chat: ChatState): Boolean =
        chat is ChatState.Ready && !chat.data.agentBusy && !chat.data.loadingHistory

    private suspend fun dispatchControlCommand(worker: Worker, kind: SessionControlKind): Result<Long, String> {
        val sent = sendControlCommand(worker, kind)
        if (sent is Result.Failure) {
            failWorker(worker, sent.error)
            return sent
        }
        return recordPendingControl(kind)
    }

    private suspend fun sendControlCommand(worker: Worker, kind: SessionControlKind): Result<Unit, String> =
        if (kind == SessionControlKind.Stop) worker.gateway.stop() else worker.gateway.clear()

    private fun recordPendingControl(kind: SessionControlKind): Result<Long, String> {
        val id = UUID.randomUUID().mostSignificantBits
        updateLocal { current -> applyPendingControl(current, id, kind) }
        return if (isWorkerTerminal(currentLocal().workerPhase)) Result.Failure("The conversation is closed.")
        else Result.Success(id)
    }

    private fun applyPendingControl(
        current: ProjectSessionDetails,
        id: Long,
        kind: SessionControlKind,
    ): ProjectSessionDetails =
        if (isWorkerTerminal(current.workerPhase)) current else current.copy(
            pendingControlId = id,
            pendingControlKind = kind,
            chat = controlPendingChat(current.chat, kind),
        )

    private fun controlPendingChat(chat: ChatState, kind: SessionControlKind): ChatState {
        val cleanData = chat.data.copy(error = null)
        return if (kind == SessionControlKind.Stop) ChatState.Responding(cleanData, stopping = true)
        else ChatState.Clearing(cleanData)
    }

    private suspend fun awaitControlCompletion(worker: Worker, controlId: Long): Result<Unit, String> {
        state.first { isControlSettled(worker, controlId) }
        return resolveControlOutcome(worker, controlId)
    }

    private fun isControlSettled(worker: Worker, controlId: Long): Boolean {
        val current = currentLocal()
        return isWorkerChangedOrTerminal(worker, current.workerPhase) || current.pendingControlId != controlId
    }

    private fun resolveControlOutcome(worker: Worker, controlId: Long): Result<Unit, String> {
        val current = currentLocal()
        if (isWorkerChangedOrTerminal(worker, current.workerPhase)) {
            return Result.Failure(current.chat.data.error ?: "The conversation is closed.")
        }
        val avail = available()
        if (avail is Result.Failure) return avail
        return finishControlOutcome(current.lastControl, controlId)
    }

    private fun finishControlOutcome(lastControl: SessionControlResult?, controlId: Long): Result<Unit, String> {
        val response = if (lastControl != null && lastControl.id == controlId) lastControl.result
        else Result.Failure("The chat control is unavailable.")
        if (response is Result.Success) touch()
        return response
    }

    suspend fun loadOlder(): Result<Unit, String> = withAdmission { loadOlderAdmitted() }

    private suspend fun loadOlderAdmitted(): Result<Unit, String> {
        var reserved = false
        return try {
            loadOlderReserved { reserved = true }
        } finally {
            if (reserved) releaseHistoryRequest()
        }
    }

    private suspend fun loadOlderReserved(onReserved: () -> Unit): Result<Unit, String> =
        when (val loaded = gate.withLock { reserveAndLoadForHistoryLocked(onReserved) }) {
            is Result.Failure -> loaded
            is Result.Success -> awaitAndLoadHistory(loaded.value)
        }

    private suspend fun reserveAndLoadForHistoryLocked(onReserved: () -> Unit): Result<Worker, String> {
        val ready = reserveHistoryRequestLocked()
        if (ready is Result.Failure) return ready
        onReserved()
        return ensureLoadedLocked()
    }

    private fun reserveHistoryRequestLocked(): Result<Unit, String> {
        val valid = validateHistoryReservation()
        if (valid is Result.Failure) return valid
        updateLocal { it.copy(historyRequests = it.historyRequests + 1) }
        return Result.Success(Unit)
    }

    private fun validateHistoryReservation(): Result<Unit, String> {
        val avail = available()
        if (avail is Result.Failure) return avail
        val cur = currentLocal()
        if (cur.pendingControlId != null) return Result.Failure("The chat control is in progress.")
        if (cur.activeScheduledId != null) return Result.Failure("A scheduled turn is running.")
        return Result.Success(Unit)
    }

    private suspend fun releaseHistoryRequest() {
        withContext(NonCancellable) {
            updateLocal { it.copy(historyRequests = (it.historyRequests - 1).coerceAtLeast(0)) }
        }
    }

    private suspend fun awaitAndLoadHistory(worker: Worker): Result<Unit, String> {
        state.first { isWorkerPastStarting(worker) }
        return gate.withLock { loadHistoryLocked(worker) }
    }

    private fun isWorkerPastStarting(worker: Worker): Boolean {
        val phase = currentLocal().workerPhase
        return isWorkerChangedOrTerminal(worker, phase) || phase != SessionWorkerPhase.Starting
    }

    private suspend fun loadHistoryLocked(worker: Worker): Result<Unit, String> {
        val valid = validateHistoryWorker(worker)
        if (valid is Result.Failure) return valid
        return worker.gate.withLock { loadHistoryOnWorkerLocked(worker) }
    }

    private fun validateHistoryWorker(worker: Worker): Result<Unit, String> {
        val avail = available()
        if (avail is Result.Failure) return avail
        if (!isCurrentWorker(worker) || currentLocal().activeScheduledId != null) {
            return Result.Failure("The conversation changed.")
        }
        return Result.Success(Unit)
    }

    private suspend fun loadHistoryOnWorkerLocked(worker: Worker): Result<Unit, String> {
        val current = currentLocal()
        if (!canLoadHistoryNow(worker, current)) return Result.Failure("History is unavailable now.")
        val cursor = availableHistoryCursor(current.chat.data) ?: return Result.Success(Unit)
        return requestHistoryPage(worker, cursor)
    }

    private fun canLoadHistoryNow(worker: Worker, current: ProjectSessionDetails): Boolean =
        isCurrentWorker(worker) && current.workerPhase == SessionWorkerPhase.Active && isHistoryChatReady(current)

    private fun isHistoryChatReady(current: ProjectSessionDetails): Boolean =
        current.chat !is ChatState.Finishing && !current.chat.data.loadingHistory && current.pendingControlKind == null

    private fun availableHistoryCursor(data: ChatConversationData): String? =
        if (data.hasOlderMessages) data.historyCursor else null

    private suspend fun requestHistoryPage(worker: Worker, cursor: String): Result<Unit, String> =
        when (val loaded = worker.gateway.loadHistory(cursor)) {
            is Result.Failure -> {
                updateLocal { current -> setHistoryError(current, loaded.error) }
                loaded
            }
            is Result.Success -> {
                updateLocal { current -> markHistoryLoading(current) }
                touch()
                Result.Success(Unit)
            }
        }

    private fun setHistoryError(current: ProjectSessionDetails, message: String): ProjectSessionDetails =
        if (isWorkerTerminal(current.workerPhase)) current
        else current.copy(chat = current.chat.withData(current.chat.data.copy(historyError = message)))

    private fun markHistoryLoading(current: ProjectSessionDetails): ProjectSessionDetails =
        if (isWorkerTerminal(current.workerPhase)) current
        else current.copy(chat = current.chat.withData(current.chat.data.copy(loadingHistory = true, historyError = null)))

    suspend fun runScheduledTurn(prompt: String): Result<String?, String> = scheduledTurnGate.withLock {
        val turnId = UUID.randomUUID().mostSignificantBits
        when (val admitted = admitScheduledTurn()) {
            is Result.Failure -> admitted
            is Result.Success -> runAdmittedScheduledTurn(turnId, prompt)
        }
    }

    private suspend fun admitScheduledTurn(): Result<Unit, String> = withAdmission {
        gate.withLock { reserveScheduledTurnLocked() }
    }

    private fun reserveScheduledTurnLocked(): Result<Unit, String> {
        val ready = requireScheduledAvailable()
        if (ready is Result.Failure) return ready
        updateLocal { it.copy(scheduledCount = it.scheduledCount + 1) }
        return Result.Success(Unit)
    }

    private suspend fun runAdmittedScheduledTurn(turnId: Long, prompt: String): Result<String?, String> =
        try {
            executeScheduledTurn(turnId, prompt)
        } finally {
            cleanupScheduledTurn(turnId)
        }

    private suspend fun executeScheduledTurn(turnId: Long, prompt: String): Result<String?, String> =
        when (val acquired = acquireScheduledWorker(turnId)) {
            is Result.Failure -> acquired
            is Result.Success -> runScheduledTurnOnWorker(acquired.value, turnId, prompt)
        }

    private suspend fun acquireScheduledWorker(turnId: Long): Result<Worker, String> =
        when (val initial = gate.withLock { ensureScheduledWorkerLocked(turnId) }) {
            is Result.Failure -> initial
            is Result.Success -> waitForScheduledWorker(turnId, initial.value)
        }

    private suspend fun ensureScheduledWorkerLocked(turnId: Long): Result<Worker, String> {
        val ready = requireScheduledAvailable()
        if (ready is Result.Failure) return ready
        return ensureLoadedLocked(ConversationOrigin.Scheduled, turnId)
    }

    private suspend fun waitForScheduledWorker(turnId: Long, worker: Worker): Result<Worker, String> =
        when (val step = awaitAndConfirmScheduledWorker(worker, turnId)) {
            is Result.Failure -> step
            is Result.Success -> continueScheduledWorkerWait(turnId, worker, step.value)
        }

    private suspend fun awaitAndConfirmScheduledWorker(worker: Worker, turnId: Long): Result<Worker?, String> {
        state.first { isScheduledWorkerReady(worker) }
        return gate.withLock { confirmScheduledWorkerLocked(worker, turnId) }
    }

    private suspend fun continueScheduledWorkerWait(
        turnId: Long,
        worker: Worker,
        reopened: Worker?,
    ): Result<Worker, String> =
        if (reopened == null) Result.Success(worker) else waitForScheduledWorker(turnId, reopened)

    private fun isScheduledWorkerReady(worker: Worker): Boolean {
        val current = currentLocal()
        return isWorkerChangedOrTerminal(worker, current.workerPhase) || isIdleForScheduledTurn(current)
    }

    private fun isIdleForScheduledTurn(current: ProjectSessionDetails): Boolean =
        canSubmitNow(current) && hasNoScheduledBlockers(current)

    private fun hasNoScheduledBlockers(current: ProjectSessionDetails): Boolean =
        current.pendingControlId == null && current.queuedPrompt == null && current.historyRequests == 0

    private suspend fun confirmScheduledWorkerLocked(worker: Worker, turnId: Long): Result<Worker?, String> {
        val valid = validateScheduledWorkerAlive(worker)
        if (valid is Result.Failure) return valid
        if (worker.origin.displayPolicy == ConversationOrigin.Scheduled.displayPolicy) {
            currentCoroutineContext().ensureActive()
            updateLocal { it.copy(activeScheduledId = turnId) }
            return Result.Success(null)
        }
        return reopenScheduledWorkerLocked(turnId)
    }

    private fun validateScheduledWorkerAlive(worker: Worker): Result<Unit, String> {
        val ready = requireScheduledAvailable()
        if (ready is Result.Failure) return ready
        val current = currentLocal()
        if (isWorkerChangedOrTerminal(worker, current.workerPhase)) {
            return Result.Failure(current.chat.data.error ?: "The conversation stopped.")
        }
        return Result.Success(Unit)
    }

    private suspend fun reopenScheduledWorkerLocked(turnId: Long): Result<Worker?, String> =
        when (val closed = closeLoadedLocked()) {
            is Result.Failure -> closed
            is Result.Success -> ensureLoadedLocked(ConversationOrigin.Scheduled, turnId)
        }

    private suspend fun runScheduledTurnOnWorker(worker: Worker, turnId: Long, prompt: String): Result<String?, String> =
        when (val cleared = executeControl(worker, SessionControlKind.Clear)) {
            is Result.Failure -> cleared
            is Result.Success -> submitAndAwaitScheduledTurn(worker, turnId, prompt)
        }

    private suspend fun submitAndAwaitScheduledTurn(worker: Worker, turnId: Long, prompt: String): Result<String?, String> {
        val priorCount = currentLocal().chat.data.messages.size
        return when (val sent = gate.withLock { submitScheduledPromptLocked(worker, turnId, prompt) }) {
            is Result.Failure -> sent
            is Result.Success -> awaitScheduledTurnResult(priorCount)
        }
    }

    private suspend fun submitScheduledPromptLocked(worker: Worker, turnId: Long, prompt: String): Result<Unit, String> {
        val valid = validateScheduledSubmitWorker(worker, turnId)
        if (valid is Result.Failure) return valid
        currentCoroutineContext().ensureActive()
        return submitToWorker(worker, ChatPrompt(prompt, emptyList()))
    }

    private fun isActiveScheduledWorker(worker: Worker, turnId: Long): Boolean =
        isCurrentWorker(worker) && currentLocal().activeScheduledId == turnId

    private fun validateScheduledSubmitWorker(worker: Worker, turnId: Long): Result<Unit, String> {
        val ready = requireScheduledAvailable()
        if (ready is Result.Failure) return ready
        if (!isActiveScheduledWorker(worker, turnId)) return Result.Failure("The conversation changed.")
        return Result.Success(Unit)
    }

    private suspend fun awaitScheduledTurnResult(priorCount: Int): Result<String?, String> {
        val settled = state.first { isScheduledTurnSettled(it) }
        return extractScheduledTurnOutput(settled, priorCount)
    }

    private fun isScheduledTurnSettled(state: ProjectSessionState): Boolean =
        state.chat is ChatState.Ready || state.chat is ChatState.Failed || isSessionUnavailableForScheduled(state)

    private fun isSessionUnavailableForScheduled(state: ProjectSessionState): Boolean =
        state.availability != SessionAvailability.Open || state.unloading

    private fun extractScheduledTurnOutput(settled: ProjectSessionState, priorCount: Int): Result<String?, String> {
        if (isSessionUnavailableForScheduled(settled)) return Result.Failure("The conversation is unavailable.")
        val chat = settled.chat
        if (chat is ChatState.Failed) return Result.Failure(chat.message)
        return Result.Success(assistantOutputAfter(chat.data.messages, priorCount))
    }

    private suspend fun cleanupScheduledTurn(turnId: Long) {
        withContext(NonCancellable + dispatchers.io) {
            gate.withLock { cleanupScheduledTurnLocked(turnId) }
        }
    }

    private suspend fun cleanupScheduledTurnLocked(turnId: Long) {
        if (currentLocal().activeScheduledId == turnId) closeScheduledWorkerOnCleanup()
        updateLocal { current -> decrementScheduledTurn(current, turnId) }
        touch()
    }

    private suspend fun closeScheduledWorkerOnCleanup() {
        val closed = closeLoadedLocked()
        if (closed is Result.Failure) publishFailure(closed.error)
    }

    private fun decrementScheduledTurn(current: ProjectSessionDetails, turnId: Long): ProjectSessionDetails {
        val nextActive = if (current.activeScheduledId == turnId) null else current.activeScheduledId
        val nextCount = (current.scheduledCount - 1).coerceAtLeast(0)
        return current.copy(activeScheduledId = nextActive, scheduledCount = nextCount)
    }

    private fun requireScheduledAvailable(): Result<Unit, String> {
        val avail = available()
        if (avail is Result.Failure) return avail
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
