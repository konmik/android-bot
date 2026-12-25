package com.zoffl.android.bot.stateful.projects

import com.zoffl.android.bot.gateway.runtime.ChatPrompt
import com.zoffl.android.bot.gateway.runtime.PiActivity
import com.zoffl.android.bot.gateway.runtime.PiSessionEvent
import com.zoffl.android.bot.stateful.chat.ChatConversationData
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.stateful.chat.ConversationSubmission
import com.zoffl.android.bot.stateful.chat.SubmissionObservation
import com.zoffl.android.bot.stateful.chat.data
import com.zoffl.android.bot.stateful.chat.finishIn
import com.zoffl.android.bot.stateful.chat.observe
import com.zoffl.android.bot.stateful.chat.receive
import com.zoffl.android.bot.stateful.chat.restoreDraft
import com.zoffl.android.bot.stateful.chat.withData
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.UiText

data class SessionControlEventInfo(val kind: SessionControlKind, val accepted: Boolean, val error: String?)

data class SessionReceiveTransition(val next: ProjectSessionDetails, val rejectedToEmit: ChatPrompt?)

data class SessionReceiveStepEffect(
    val settledAfterFinishing: ProjectSessionDetails? = null,
    val shouldDispatchQueued: Boolean = false,
    val rejectedToEmit: ChatPrompt? = null,
)

fun startingWorkerDetails(current: ProjectSessionDetails): ProjectSessionDetails = current.copy(
    workerPhase = SessionWorkerPhase.Starting,
    queuedPrompt = null,
    submission = null,
    steering = null,
    pendingControlId = null,
    pendingControlKind = null,
    lastControl = null,
    requiresDeviceAccess = false,
    chat = ChatState.Starting(current.chat.data.copy(error = null, historyCursor = null)),
)

fun beginClosingDetails(
    data: ProjectSessionDetails,
    closeToken: String,
    error: String? = null,
): ProjectSessionDetails {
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
    error = error?.let(UiText::Literal) ?: current.error,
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

fun controlEventInfo(event: PiSessionEvent): SessionControlEventInfo? = when (event) {
    is PiSessionEvent.StopReply -> SessionControlEventInfo(SessionControlKind.Stop, event.accepted, event.error)
    is PiSessionEvent.ClearReply -> SessionControlEventInfo(SessionControlKind.Clear, event.accepted, event.error)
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

private fun clearErrorIfCleared(settled: ChatState, control: SessionControlEventInfo?): ChatState =
    if (control != null && control.kind == SessionControlKind.Clear && control.accepted) {
        settled.withData(settled.data.copy(error = null))
    } else settled

private fun controlResult(control: SessionControlEventInfo): Result<Unit, String> =
    if (control.accepted) Result.Success(Unit) else Result.Failure(control.error ?: "The chat control failed.")

private fun controlOutcomeFor(current: ProjectSessionDetails, control: SessionControlEventInfo?): SessionControlResult? {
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
    control: SessionControlEventInfo?,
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

fun computeReceiveTransition(
    current: ProjectSessionDetails,
    event: PiSessionEvent,
    control: SessionControlEventInfo?,
): SessionReceiveTransition {
    val controlAccepted = control != null && control.accepted
    val observation = observeSubmission(current, event, controlAccepted)
    val received = if (observation != null) observation.chat else current.chat.receive(event)
    val settled = finishSubmissionIfAccepted(current.submission, received, controlAccepted)
    val controlledChat = clearErrorIfCleared(settled, control)
    val next = nextSessionDetails(current, event, control, controlAccepted, observation, controlledChat)
    return SessionReceiveTransition(next, rejectedPromptForEvent(current, event, observation))
}

fun shouldFinishDeviceTurn(current: ProjectSessionDetails, next: ProjectSessionDetails): Boolean =
    current.chat is ChatState.Responding && next.chat is ChatState.Ready && !isWorkerTerminal(next.workerPhase)

fun finishingDetails(current: ProjectSessionDetails, next: ProjectSessionDetails): ProjectSessionDetails =
    next.copy(
        pendingControlId = current.pendingControlId,
        pendingControlKind = current.pendingControlKind,
        lastControl = current.lastControl,
        chat = ChatState.Finishing(next.chat.data),
    )

fun mergeSettledDetails(current: ProjectSessionDetails, settled: ProjectSessionDetails): ProjectSessionDetails =
    current.copy(
        workerPhase = settled.workerPhase,
        chat = settled.chat,
        pendingControlId = settled.pendingControlId,
        pendingControlKind = settled.pendingControlKind,
        lastControl = settled.lastControl,
        submission = settled.submission,
        steering = settled.steering,
    )

fun clearQueuedIfNotTerminal(current: ProjectSessionDetails, error: String): ProjectSessionDetails {
    if (isWorkerTerminal(current.workerPhase)) return current
    return clearQueuedPromptWithError(current, error)
}

private fun clearQueuedPromptWithError(current: ProjectSessionDetails, error: String): ProjectSessionDetails {
    val nextError = current.chat.data.error ?: UiText.Literal(error)
    return current.copy(queuedPrompt = null, chat = current.chat.withData(current.chat.data.copy(error = nextError)))
}

fun nonBlankInstruction(result: Result<String?, String>): String? {
    if (result !is Result.Success) return null
    val text = result.value
    return if (text != null && text.isNotBlank()) text else null
}

fun applyLoadedInstructions(current: ProjectSessionDetails, rev: Long, text: String?): ProjectSessionDetails =
    if (current.instructionsRevision == rev && current.chat.data.historyPageRevision == rev) {
        current.copy(botInstructions = text, loadedInstructionsRevision = rev)
    } else current

fun hasQueuedPromptBlocker(cur: ProjectSessionDetails): Boolean =
    cur.pendingControlId != null || cur.scheduledCount > 0 || cur.queuedPrompt != null

fun validateSteerState(current: ProjectSessionDetails, prompt: ChatPrompt): Result<Unit, String> {
    if (current.pendingControlId != null) return Result.Failure("The chat control is in progress.")
    if (!canSteerNow(current, prompt)) return Result.Failure("The conversation cannot be steered now.")
    return Result.Success(Unit)
}

private fun canSteerNow(current: ProjectSessionDetails, prompt: ChatPrompt): Boolean =
    isActiveBusyResponding(current) && current.steering == null && !isBlankPrompt(prompt)

private fun isActiveBusyResponding(current: ProjectSessionDetails): Boolean =
    current.workerPhase == SessionWorkerPhase.Active && current.chat is ChatState.Responding && current.chat.data.agentBusy

fun applySteeringState(current: ProjectSessionDetails, submitted: ChatPrompt): ProjectSessionDetails =
    if (isWorkerTerminal(current.workerPhase)) current else current.copy(
        steering = submitted,
        chat = current.chat.withData(current.chat.data.copy(error = null)),
    )

fun checkNoQueuedWorkForClear(cur: ProjectSessionDetails): Result<Unit, String> =
    if (hasScheduledOrQueuedPrompt(cur)) Result.Failure("The conversation has queued work.") else Result.Success(Unit)

private fun hasScheduledOrQueuedPrompt(cur: ProjectSessionDetails): Boolean =
    if (cur.scheduledCount > 0) true else hasQueuedPrompt(cur)

private fun hasQueuedPrompt(cur: ProjectSessionDetails): Boolean =
    cur.queuedPrompt != null

fun isControlAllowed(current: ProjectSessionDetails, kind: SessionControlKind): Boolean {
    if (current.workerPhase != SessionWorkerPhase.Active) return false
    return if (kind == SessionControlKind.Stop) current.chat is ChatState.Responding
    else isClearAllowed(current.chat)
}

private fun isClearAllowed(chat: ChatState): Boolean =
    chat is ChatState.Ready && !chat.data.agentBusy && !chat.data.loadingHistory

fun applyPendingControl(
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

fun isHistoryChatReady(current: ProjectSessionDetails): Boolean =
    current.chat !is ChatState.Finishing && !current.chat.data.loadingHistory && current.pendingControlKind == null

fun availableHistoryCursor(data: ChatConversationData): String? =
    if (data.hasOlderMessages) data.historyCursor else null

fun setHistoryError(current: ProjectSessionDetails, message: String): ProjectSessionDetails =
    if (isWorkerTerminal(current.workerPhase)) current
    else current.copy(chat = current.chat.withData(current.chat.data.copy(historyError = UiText.Literal(message))))

fun markHistoryLoading(current: ProjectSessionDetails): ProjectSessionDetails =
    if (isWorkerTerminal(current.workerPhase)) current
    else current.copy(chat = current.chat.withData(current.chat.data.copy(loadingHistory = true, historyError = null)))

fun isIdleForScheduledTurn(current: ProjectSessionDetails): Boolean =
    canSubmitNow(current) && hasNoScheduledBlockers(current)

private fun hasNoScheduledBlockers(current: ProjectSessionDetails): Boolean =
    current.pendingControlId == null && current.queuedPrompt == null && current.historyRequests == 0

fun isScheduledTurnSettled(state: ProjectSessionState): Boolean =
    state.chat is ChatState.Ready || state.chat is ChatState.Failed || isSessionUnavailableForScheduled(state)

fun isSessionUnavailableForScheduled(state: ProjectSessionState): Boolean =
    state.availability != SessionAvailability.Open || state.unloading

fun extractScheduledTurnOutput(settled: ProjectSessionState, priorCount: Int): Result<String?, String> {
    if (isSessionUnavailableForScheduled(settled)) return Result.Failure("The conversation is unavailable.")
    val chat = settled.chat
    if (chat is ChatState.Failed) return Result.Failure(chat.message)
    return Result.Success(assistantOutputAfter(chat.data.messages, priorCount))
}

fun decrementScheduledTurn(current: ProjectSessionDetails, turnId: Long): ProjectSessionDetails {
    val nextActive = if (current.activeScheduledId == turnId) null else current.activeScheduledId
    val nextCount = (current.scheduledCount - 1).coerceAtLeast(0)
    return current.copy(activeScheduledId = nextActive, scheduledCount = nextCount)
}
