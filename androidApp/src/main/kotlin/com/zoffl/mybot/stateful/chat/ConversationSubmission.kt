package com.zoffl.mybot.stateful.chat

import com.zoffl.mybot.gateway.runtime.SessionEvent
import com.zoffl.mybot.gateway.runtime.SessionOperation
import com.zoffl.mybot.gateway.runtime.isSnapshot
import com.zoffl.mybot.gateway.runtime.operation

data class SubmissionStatus(val phase: ChatPhase, val busy: Boolean, val activity: PiActivity, val message: String?)

data class SubmissionObservation(val submission: ConversationSubmission, val chat: ChatState)

data class ConversationSubmission(
    val id: String,
    val prompt: ChatPrompt,
    val previousUserIds: Set<String?>,
    val pendingMessage: ChatMessage?,
    val nativeStatus: SubmissionStatus,
    val accepted: Boolean = false,
    val complete: Boolean = false,
)

private fun submissionStatus(chat: ChatState) = SubmissionStatus(chat.phase, chat.agentBusy, chat.activity, chat.activityMessage)

fun conversationSubmission(id: String, initial: ChatState, prompt: ChatPrompt) = ConversationSubmission(
    id, prompt, initial.messages.filter { it.role == ChatRole.User }.map { it.id }.toSet(),
    ChatMessage(ChatRole.User, buildList {
        if (prompt.text.isNotEmpty()) add(ChatContent.Text(prompt.text))
        addAll(prompt.images.map { ChatContent.Image(it) })
    }, id = "pending:$id"), submissionStatus(initial),
)

fun ConversationSubmission.showIn(chat: ChatState): ChatState = chat.copy(
    phase = ChatPhase.Responding, messages = chat.messages + listOfNotNull(pendingMessage), rejectedPrompt = null, error = null,
)

fun ConversationSubmission.restoreDraft(chat: ChatState): ChatState = if (accepted) chat else chat.copy(
    messages = chat.messages.filterNot { it.id == "pending:$id" }, rejectedPrompt = prompt,
)

fun ConversationSubmission.finishIn(chat: ChatState): ChatState = chat.copy(
    phase = nativeStatus.phase, messages = chat.messages.filterNot { it.id == "pending:$id" },
)

fun ConversationSubmission.observe(chat: ChatState, event: SessionEvent): SubmissionObservation {
    val reply = event.operation == SessionOperation.Prompt && event.id == id
    val rejected = reply && !event.success
    val received = chat.copy(messages = chat.messages.filterNot { it.id == "pending:$id" }).receive(event)
    val present = received.messages.any { message ->
        message.role == ChatRole.User && message.id != null && message.id !in previousUserIds &&
            message.text == (if (prompt.images.isNotEmpty() && prompt.text.isBlank()) "" else prompt.text) &&
            message.content.filterIsInstance<ChatContent.Image>().map { it.image.mimeType } == prompt.images.map { it.mimeType }
    }
    val overlay = pendingMessage.takeUnless { present || rejected }
    val native = if (event.isSnapshot) submissionStatus(received) else nativeStatus
    val corrected = if (rejected) received.copy(phase = native.phase, agentBusy = native.busy, activity = native.activity,
        activityMessage = native.message, rejectedPrompt = prompt) else received
    val acknowledged = accepted || reply && event.success
    val finished = corrected.phase == ChatPhase.Failed || rejected || acknowledged && present &&
        event.isSnapshot && corrected.phase == ChatPhase.Ready
    return SubmissionObservation(copy(pendingMessage = overlay, nativeStatus = native, accepted = acknowledged, complete = finished),
        corrected.copy(phase = if (!finished && corrected.phase == ChatPhase.Ready) ChatPhase.Responding else corrected.phase,
            messages = corrected.messages + listOfNotNull(overlay)))
}
