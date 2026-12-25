package com.zoffl.android.bot.stateful.chat

import com.zoffl.android.bot.BuildConfig
import com.zoffl.android.bot.R
import com.zoffl.android.bot.gateway.runtime.PiSessionEvent
import com.zoffl.android.bot.gateway.runtime.SessionSnapshot
import com.zoffl.android.bot.util.UiText

fun ChatState.receive(event: PiSessionEvent): ChatState =
    receivePrimaryEvent(event) ?: receiveControlEvent(event)

private fun ChatState.receivePrimaryEvent(event: PiSessionEvent): ChatState? = when (event) {
    is PiSessionEvent.Snapshot -> receiveSnapshot(event.snapshot, event.error)
    is PiSessionEvent.HistoryReply -> receiveHistoryReply(event)
    is PiSessionEvent.Fatal -> receiveFatal(event)
    else -> null
}

private fun ChatState.receiveControlEvent(event: PiSessionEvent): ChatState = when (event) {
    is PiSessionEvent.PromptReply -> receiveSimpleReply(event.accepted, event.error)
    is PiSessionEvent.SteerReply -> receiveSimpleReply(event.accepted, event.error)
    is PiSessionEvent.StopReply -> receiveStopReply(event)
    is PiSessionEvent.ClearReply -> receiveClearReply(event)
    else -> this
}

private fun ChatState.receiveHistoryReply(event: PiSessionEvent.HistoryReply): ChatState {
    if (event.accepted) return withData(data.copy(loadingHistory = false, historyError = null))
    val error = event.error?.let(UiText::Literal) ?: UiText.Resource(R.string.chat_error_load_older_messages)
    return withData(data.copy(loadingHistory = false, historyError = error))
}

private fun ChatState.receiveSimpleReply(accepted: Boolean, error: String?): ChatState =
    if (accepted) this else reject(error)

private fun ChatState.receiveStopReply(event: PiSessionEvent.StopReply): ChatState =
    if (event.accepted) acceptStop() else rejectStop(event.error)

private fun ChatState.acceptStop(): ChatState {
    val next = data.copy(loadingHistory = false, historyError = null)
    return if (!next.agentBusy) ChatState.Ready(next) else ChatState.Responding(next, stopping = false)
}

private fun ChatState.rejectStop(error: String?): ChatState =
    if (this is ChatState.Responding) ChatState.Responding(data.copy(error = rejectionMessage(error)), stopping = false)
    else reject(error)

private fun ChatState.receiveClearReply(event: PiSessionEvent.ClearReply): ChatState =
    if (event.accepted) acceptClear() else rejectClear(event.error)

private fun ChatState.acceptClear(): ChatState {
    val next = data.copy(loadingHistory = false, historyError = null, error = null)
    return busyOrReady(next)
}

private fun ChatState.rejectClear(error: String?): ChatState =
    if (this is ChatState.Clearing) busyOrReady(data.copy(error = rejectionMessage(error)))
    else reject(error)

private fun ChatState.receiveFatal(event: PiSessionEvent.Fatal): ChatState =
    ChatState.Failed(data.copy(agentBusy = false, loadingHistory = false, error = UiText.Literal(event.error)), event.error)

private fun busyOrReady(next: ChatConversationData): ChatState =
    if (next.agentBusy) ChatState.Responding(next) else ChatState.Ready(next)

private fun rejectionMessage(error: String?): UiText =
    error?.let(UiText::Literal) ?: UiText.Resource(R.string.chat_error_rejected_request, listOf(BuildConfig.APP_NAME))

private fun ChatState.reject(error: String?): ChatState {
    val next = data.copy(error = rejectionMessage(error))
    return if (this is ChatState.Starting) ChatState.Failed(next, startingRejectionReason(error)) else withData(next)
}

private fun startingRejectionReason(error: String?): String = error ?: "Request rejected."

private fun ChatState.receiveSnapshot(snapshot: SessionSnapshot, error: String?): ChatState {
    val nextData = snapshotData(data, snapshot, error)
    return snapshotState(this, nextData, snapshot)
}

private fun snapshotData(
    current: ChatConversationData,
    snapshot: SessionSnapshot,
    error: String?,
): ChatConversationData = current.copy(
    model = snapshot.model,
    modelName = snapshot.modelName,
    messages = snapshot.messages,
    completedAssistantMessage = snapshot.completedAssistantMessage,
    historyCursor = snapshot.historyCursor,
    historyPageRevision = nextHistoryPageRevision(current, snapshot),
    hasOlderMessages = snapshot.hasOlderMessages,
    agentBusy = snapshot.isBusy,
    thinkingLevel = snapshot.thinkingLevel,
    activity = snapshot.activity,
    activityMessage = snapshot.activityMessage,
    error = error?.let(UiText::Literal),
)

private fun nextHistoryPageRevision(current: ChatConversationData, snapshot: SessionSnapshot): Long =
    if (current.historyCursor == snapshot.historyCursor) current.historyPageRevision else current.historyPageRevision + 1

private fun snapshotState(current: ChatState, nextData: ChatConversationData, snapshot: SessionSnapshot): ChatState = when {
    current is ChatState.Clearing -> ChatState.Clearing(nextData)
    snapshot.isStreaming || snapshot.isBusy -> ChatState.Responding(nextData, stopping = isStopping(current))
    else -> ChatState.Ready(nextData)
}

private fun isStopping(state: ChatState): Boolean =
    state is ChatState.Responding && state.stopping
