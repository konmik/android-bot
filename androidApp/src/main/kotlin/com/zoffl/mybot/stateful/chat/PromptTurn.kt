package com.zoffl.mybot.stateful.chat

import com.zoffl.mybot.gateway.runtime.SessionEvent
import com.zoffl.mybot.gateway.runtime.hasNativeState
import com.zoffl.mybot.gateway.runtime.receive

data class PromptTurnState(val unacceptedPrompt: ChatPrompt? = null, val complete: Boolean = false)

data class PromptNativeStatus(val phase: ChatPhase, val activity: PiActivity, val activityMessage: String?, val busy: Boolean) {
    constructor(state: ChatState) : this(state.phase, state.activity, state.activityMessage, state.agentBusy)
    fun restore(state: ChatState) = state.copy(phase = phase, activity = activity, activityMessage = activityMessage, agentBusy = busy)
}

data class PromptTurnTransition(val turn: PromptTurn, val chat: ChatState)

data class PromptTurn(
    val id: String,
    val prompt: ChatPrompt,
    val previousUsers: Set<String?>,
    val pendingMessage: ChatMessage?,
    val nativeStatus: PromptNativeStatus,
    val state: PromptTurnState,
) {
    constructor(id: String, initialState: ChatState, prompt: ChatPrompt) : this(
        id, prompt, initialState.messages.filter { it.role == ChatRole.User }.map { it.id }.toSet(),
        ChatMessage(ChatRole.User, buildList {
            if (prompt.text.isNotBlank()) add(ChatContent.Text(prompt.text))
            addAll(prompt.images.map { image -> ChatContent.Image(image) })
        }, id = "pending:$id"), PromptNativeStatus(initialState), PromptTurnState(unacceptedPrompt = prompt),
    )

    fun start(state: ChatState): ChatState = state.copy(
        phase = ChatPhase.Responding,
        messages = state.messages + listOfNotNull(pendingMessage),
        error = null,
        rejectedPrompt = null,
    )

    fun failure(state: ChatState): ChatState = if (this.state.unacceptedPrompt == null) state else state.copy(
        messages = state.messages.filterNot { it.id == "pending:$id" },
        rejectedPrompt = prompt,
    )

    fun receive(state: ChatState, event: SessionEvent): PromptTurnTransition {
        val response = event.type == "response" && event.command == "prompt" && event.id == id
        val received = state.copy(messages = state.messages.filterNot { it.id == "pending:$id" }).receive(event)
        val hasNativePrompt = received.messages.lastOrNull { it.role == ChatRole.User }
            ?.let { it.id != null && it.id !in previousUsers } == true
        val pending = if (hasNativePrompt || response && !event.success) null else pendingMessage
        val native = if (event.hasNativeState) PromptNativeStatus(received) else nativeStatus
        val next = if (response && !event.success) native.restore(received).copy(rejectedPrompt = prompt) else received
        val accepted = this.state.unacceptedPrompt == null || response && event.success
        val complete = next.phase == ChatPhase.Failed || response && !event.success ||
            accepted && event.type == "snapshot" && !event.data!!.isStreaming && !event.data.isBusy && hasNativePrompt
        return PromptTurnTransition(
            copy(pendingMessage = pending, nativeStatus = native, state = PromptTurnState(if (accepted) null else prompt, complete)),
            next.copy(
                phase = if (!complete && next.phase == ChatPhase.Ready) ChatPhase.Responding else next.phase,
                messages = next.messages + listOfNotNull(pending),
            ),
        )
    }
}
