package com.zoffl.android.bot.stateful.chat

import com.zoffl.android.bot.gateway.runtime.ChatContent
import com.zoffl.android.bot.gateway.runtime.ChatMessage
import com.zoffl.android.bot.gateway.runtime.ChatPrompt
import com.zoffl.android.bot.gateway.runtime.ChatRole
import com.zoffl.android.bot.gateway.runtime.PiActivity
import com.zoffl.android.bot.gateway.runtime.PiSessionEvent
import com.zoffl.android.bot.gateway.runtime.chatMessageText
import com.zoffl.android.bot.util.UiText

data class SubmissionStatus(val phase: ChatPhase, val busy: Boolean, val activity: PiActivity, val message: String?)

data class SubmissionObservation(val submission: ConversationSubmission, val chat: ChatState, val rejected: Boolean = false)

data class ConversationSubmission(
    val id: String,
    val prompt: ChatPrompt,
    val previousUserIds: Set<String?>,
    val pendingMessage: ChatMessage?,
    val nativeStatus: SubmissionStatus,
    val accepted: Boolean = false,
    val complete: Boolean = false,
)

private fun submissionStatus(chat: ChatState) =
    SubmissionStatus(chatPhaseOf(chat), chat.data.agentBusy, chat.data.activity, chat.data.activityMessage)

fun conversationSubmission(id: String, initial: ChatState, prompt: ChatPrompt) = ConversationSubmission(
    id, prompt, initial.data.messages.filter { it.role == ChatRole.User }.map { it.id }.toSet(),
    ChatMessage(ChatRole.User, buildList {
        if (prompt.text.isNotEmpty()) add(ChatContent.Text(prompt.text))
        addAll(prompt.images.map { ChatContent.Image(it) })
    }, id = "pending:$id"),
    submissionStatus(initial),
)

fun ConversationSubmission.showIn(chat: ChatState): ChatState = ChatState.Responding(
    chat.data.copy(messages = chat.data.messages + listOfNotNull(pendingMessage), error = null),
)

fun ConversationSubmission.restoreDraft(chat: ChatState): ChatState = if (accepted) chat else chat.withData(
    chat.data.copy(messages = chat.data.messages.filterNot { it.id == "pending:$id" }),
)

fun ConversationSubmission.finishIn(chat: ChatState): ChatState =
    stateForPhase(chat, nativeStatus.phase, withoutPendingData(chat.data, id))

fun ConversationSubmission.observe(chat: ChatState, event: PiSessionEvent): SubmissionObservation {
    val rejected = isRejectedPromptReply(event)
    val received = withoutPendingMessage(chat, id).receive(event)
    val present = hasSubmittedUserMessage(received.data.messages, previousUserIds, prompt)
    val overlay = overlayMessage(pendingMessage, present, rejected)
    val native = nextNativeStatus(event, received, nativeStatus)
    val corrected = correctedChat(received, native, rejected)
    val acknowledged = isAcknowledged(accepted, event)
    val finished = isSubmissionFinished(corrected, rejected, acknowledged, present, event)
    val finalChat = finalObservedChat(chat, corrected, overlay, finished)
    return SubmissionObservation(
        copy(pendingMessage = overlay, nativeStatus = native, accepted = acknowledged, complete = finished),
        finalChat,
        rejected = rejected,
    )
}

private fun isRejectedPromptReply(event: PiSessionEvent): Boolean =
    event is PiSessionEvent.PromptReply && !event.accepted

private fun withoutPendingMessage(chat: ChatState, id: String): ChatState =
    chat.withData(withoutPendingData(chat.data, id))

private fun withoutPendingData(data: ChatConversationData, id: String): ChatConversationData {
    val pendingId = "pending:$id"
    val filtered = mutableListOf<ChatMessage>()
    for (message in data.messages) {
        addIfNotPending(filtered, message, pendingId)
    }
    return data.copy(messages = filtered)
}

private fun addIfNotPending(filtered: MutableList<ChatMessage>, message: ChatMessage, pendingId: String) {
    if (message.id != pendingId) filtered.add(message)
}

private fun hasSubmittedUserMessage(
    messages: List<ChatMessage>,
    previousUserIds: Set<String?>,
    prompt: ChatPrompt,
): Boolean {
    val expectedText = expectedSubmittedText(prompt)
    val expectedMimeTypes = promptImageMimeTypes(prompt)
    for (message in messages) {
        if (matchesSubmittedMessage(message, previousUserIds, expectedText, expectedMimeTypes)) return true
    }
    return false
}

private fun expectedSubmittedText(prompt: ChatPrompt): String =
    if (prompt.images.isNotEmpty() && prompt.text.isBlank()) "" else prompt.text

private fun promptImageMimeTypes(prompt: ChatPrompt): List<String> {
    val types = mutableListOf<String>()
    for ([_, mimeType] in prompt.images) types.add(mimeType)
    return types
}

private fun messageImageMimeTypes(message: ChatMessage): List<String> {
    val types = mutableListOf<String>()
    for (block in message.content) {
        if (block is ChatContent.Image) types.add(block.image.mimeType)
    }
    return types
}

private fun isNewUserMessage(message: ChatMessage, previousUserIds: Set<String?>): Boolean =
    message.role == ChatRole.User && message.id != null && message.id !in previousUserIds

private fun matchesSubmittedMessage(
    message: ChatMessage,
    previousUserIds: Set<String?>,
    expectedText: String,
    expectedMimeTypes: List<String>,
): Boolean = isNewUserMessage(message, previousUserIds) &&
    chatMessageText(message) == expectedText &&
    messageImageMimeTypes(message) == expectedMimeTypes

private fun overlayMessage(pending: ChatMessage?, present: Boolean, rejected: Boolean): ChatMessage? =
    if (present || rejected) null else pending

private fun nextNativeStatus(event: PiSessionEvent, received: ChatState, current: SubmissionStatus): SubmissionStatus =
    if (event is PiSessionEvent.Snapshot) submissionStatus(received) else current

private fun correctedChat(received: ChatState, native: SubmissionStatus, rejected: Boolean): ChatState {
    if (!rejected) return received
    val restoredData = received.data.copy(agentBusy = native.busy, activity = native.activity, activityMessage = native.message)
    return stateForPhase(received, native.phase, restoredData)
}

private fun stateForPhase(chat: ChatState, phase: ChatPhase, data: ChatConversationData): ChatState = when (phase) {
    ChatPhase.Ready -> ChatState.Ready(data)
    ChatPhase.Failed -> failedState(data)
    ChatPhase.Responding -> ChatState.Responding(data)
    else -> chat.withData(data)
}

private fun failedState(data: ChatConversationData): ChatState =
    ChatState.Failed(data, literalMessageOrDefault(data.error, "The session failed."))

private fun literalMessageOrDefault(error: UiText?, fallback: String): String =
    if (error is UiText.Literal) error.value else fallback

private fun isAcknowledged(accepted: Boolean, event: PiSessionEvent): Boolean =
    accepted || isAcceptedPromptReply(event)

private fun isAcceptedPromptReply(event: PiSessionEvent): Boolean =
    event is PiSessionEvent.PromptReply && event.accepted

private fun isSubmissionFinished(
    corrected: ChatState,
    rejected: Boolean,
    acknowledged: Boolean,
    present: Boolean,
    event: PiSessionEvent,
): Boolean = corrected is ChatState.Failed || rejected || isSettledSnapshot(acknowledged, present, event, corrected)

private fun isSettledSnapshot(
    acknowledged: Boolean,
    present: Boolean,
    event: PiSessionEvent,
    corrected: ChatState,
): Boolean = acknowledged && present && isReadySnapshot(event, corrected)

private fun isReadySnapshot(event: PiSessionEvent, corrected: ChatState): Boolean =
    event is PiSessionEvent.Snapshot && corrected is ChatState.Ready

private fun isRespondingStopping(state: ChatState): Boolean =
    state is ChatState.Responding && state.stopping

private fun finalObservedChat(
    chat: ChatState,
    corrected: ChatState,
    overlay: ChatMessage?,
    finished: Boolean,
): ChatState {
    val finalData = corrected.data.copy(messages = corrected.data.messages + listOfNotNull(overlay))
    return if (!finished && corrected is ChatState.Ready) {
        ChatState.Responding(finalData, stopping = isRespondingStopping(corrected) || isRespondingStopping(chat))
    } else {
        corrected.withData(finalData)
    }
}
