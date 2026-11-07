package com.zoffl.mybot.stateful.chat

import com.zoffl.mybot.gateway.runtime.SessionEvent
import com.zoffl.mybot.gateway.runtime.hasNativeState
import com.zoffl.mybot.gateway.runtime.receive

data class SubmissionStatus(
    val phase: ChatPhase,
    val busy: Boolean,
    val activity: PiActivity,
    val message: String?,
) {
    constructor(chat: ChatState) : this(chat.phase, chat.agentBusy, chat.activity, chat.activityMessage)

    fun restore(chat: ChatState): ChatState = chat.copy(phase = phase, agentBusy = busy, activity = activity, activityMessage = message)
}

data class SubmissionObservation(val submission: ConversationSubmission, val chat: ChatState)

data class ConversationSubmission(
    val id: String,
    val prompt: ChatPrompt,
    val previousUserIds: Set<String?>,
    val pendingMessage: ChatMessage?,
    val nativeStatus: SubmissionStatus,
    val accepted: Boolean = false,
    val complete: Boolean = false,
) {
    constructor(id: String, initial: ChatState, prompt: ChatPrompt) : this(
        id = id,
        prompt = prompt,
        previousUserIds = initial.messages.filter { it.role == ChatRole.User }.map { it.id }.toSet(),
        pendingMessage = ChatMessage(ChatRole.User, buildList {
            if (prompt.text.isNotBlank()) add(ChatContent.Text(prompt.text))
            addAll(prompt.images.map { ChatContent.Image(it) })
        }, id = "pending:$id"),
        nativeStatus = SubmissionStatus(initial),
    )

    val unacceptedPrompt: ChatPrompt? get() = prompt.takeUnless { accepted }

    fun showIn(chat: ChatState): ChatState = chat.copy(
        phase = ChatPhase.Responding,
        messages = chat.messages + listOfNotNull(pendingMessage),
        rejectedPrompt = null,
        error = null,
    )

    fun restoreDraft(chat: ChatState): ChatState = if (accepted) chat else chat.copy(
        messages = chat.messages.filterNot { it.id == "pending:$id" },
        rejectedPrompt = prompt,
    )

    fun observe(chat: ChatState, event: SessionEvent): SubmissionObservation {
        val reply = event.type == "response" && event.command == "prompt" && event.id == id
        val rejected = reply && !event.success
        val received = chat.copy(messages = chat.messages.filterNot { it.id == "pending:$id" }).receive(event)
        val latestUser = received.messages.lastOrNull { it.role == ChatRole.User }
        val present = latestUser?.id?.let { it !in previousUserIds } == true
        val overlay = pendingMessage.takeUnless { present || rejected }
        val native = if (event.hasNativeState) SubmissionStatus(received) else nativeStatus
        val corrected = if (rejected) native.restore(received).copy(rejectedPrompt = prompt) else received
        val acknowledged = accepted || reply && event.success
        val finished = corrected.phase == ChatPhase.Failed || rejected ||
            acknowledged && event.type == "snapshot" && corrected.phase == ChatPhase.Ready && present
        return SubmissionObservation(
            copy(pendingMessage = overlay, nativeStatus = native, accepted = acknowledged, complete = finished),
            corrected.copy(
                phase = if (!finished && corrected.phase == ChatPhase.Ready) ChatPhase.Responding else corrected.phase,
                messages = corrected.messages + listOfNotNull(overlay),
            ),
        )
    }
}
