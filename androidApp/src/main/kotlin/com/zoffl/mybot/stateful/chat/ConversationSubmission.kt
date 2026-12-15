package com.zoffl.mybot.stateful.chat

import com.zoffl.mybot.gateway.runtime.ChatContent
import com.zoffl.mybot.gateway.runtime.ChatMessage
import com.zoffl.mybot.gateway.runtime.ChatPrompt
import com.zoffl.mybot.gateway.runtime.ChatRole
import com.zoffl.mybot.gateway.runtime.PiActivity
import com.zoffl.mybot.gateway.runtime.PiSessionEvent
import com.zoffl.mybot.gateway.runtime.chatMessageText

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

fun ConversationSubmission.finishIn(chat: ChatState): ChatState {
    val cleaned = chat.data.copy(messages = chat.data.messages.filterNot { it.id == "pending:$id" })
    return when (nativeStatus.phase) {
        ChatPhase.Ready -> ChatState.Ready(cleaned)
        ChatPhase.Failed -> ChatState.Failed(cleaned, cleaned.error ?: "The session failed.")
        ChatPhase.Responding -> ChatState.Responding(cleaned)
        else -> chat.withData(cleaned)
    }
}

fun ConversationSubmission.observe(chat: ChatState, event: PiSessionEvent): SubmissionObservation {
    val reply = event is PiSessionEvent.PromptReply
    val rejected = event is PiSessionEvent.PromptReply && !event.accepted
    val received = chat.withData(chat.data.copy(messages = chat.data.messages.filterNot { it.id == "pending:$id" })).receive(event)
    val present = received.data.messages.any { message ->
        message.role == ChatRole.User && message.id != null && message.id !in previousUserIds &&
            chatMessageText(message) == (if (prompt.images.isNotEmpty() && prompt.text.isBlank()) "" else prompt.text) &&
            message.content.filterIsInstance<ChatContent.Image>().map { it.image.mimeType } == prompt.images.map { it.mimeType }
    }
    val overlay = pendingMessage.takeUnless { present || rejected }
    val native = if (event is PiSessionEvent.Snapshot) submissionStatus(received) else nativeStatus
    val corrected = if (rejected) {
        val restoredData = received.data.copy(agentBusy = native.busy, activity = native.activity, activityMessage = native.message)
        when (native.phase) {
            ChatPhase.Ready -> ChatState.Ready(restoredData)
            ChatPhase.Failed -> ChatState.Failed(restoredData, restoredData.error ?: "The session failed.")
            ChatPhase.Responding -> ChatState.Responding(restoredData)
            else -> received.withData(restoredData)
        }
    } else received
    val acknowledged = accepted || (event is PiSessionEvent.PromptReply && event.accepted)
    val finished = corrected is ChatState.Failed || rejected || acknowledged && present &&
        event is PiSessionEvent.Snapshot && corrected is ChatState.Ready
    val stopping = (corrected as? ChatState.Responding)?.stopping == true || (chat as? ChatState.Responding)?.stopping == true
    val finalData = corrected.data.copy(messages = corrected.data.messages + listOfNotNull(overlay))
    val finalChat = if (!finished && corrected is ChatState.Ready) ChatState.Responding(finalData, stopping = stopping) else corrected.withData(finalData)
    return SubmissionObservation(
        copy(pendingMessage = overlay, nativeStatus = native, accepted = acknowledged, complete = finished),
        finalChat,
        rejected = rejected,
    )
}
