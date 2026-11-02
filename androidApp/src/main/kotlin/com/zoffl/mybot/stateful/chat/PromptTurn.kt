package com.zoffl.mybot.stateful.chat

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import com.zoffl.mybot.gateway.runtime.SessionEvent
import com.zoffl.mybot.gateway.runtime.hasNativeState
import com.zoffl.mybot.gateway.runtime.receive

data class PromptTurnState(val unacceptedPrompt: ChatPrompt? = null, val complete: Boolean = false)

class PromptTurn(private val id: String, initialState: ChatState, private val prompt: ChatPrompt) {
    private data class NativeStatus(val phase: ChatPhase, val activity: PiActivity, val activityMessage: String?, val busy: Boolean) {
        constructor(state: ChatState) : this(state.phase, state.activity, state.activityMessage, state.agentBusy)
        fun restore(state: ChatState) = state.copy(phase = phase, activity = activity, activityMessage = activityMessage, agentBusy = busy)
    }

    private val previousUsers = initialState.messages.filter { it.role == ChatRole.User }.map { it.id }.toSet()
    private var pendingMessage: ChatMessage? = ChatMessage(ChatRole.User, buildList {
        if (prompt.text.isNotBlank()) add(ChatContent.Text(prompt.text))
        addAll(prompt.images.map { image -> ChatContent.Image(image) })
    }, id = "pending:$id")
    private var nativeStatus = NativeStatus(initialState)
    private val mutableState = MutableStateFlow(PromptTurnState(unacceptedPrompt = prompt))
    val state = mutableState.asStateFlow()

    fun start(state: ChatState): ChatState = state.copy(
        phase = ChatPhase.Responding,
        messages = state.messages + listOfNotNull(pendingMessage),
        error = null,
        rejectedPrompt = null,
    )

    fun failure(state: ChatState): ChatState = if (this.state.value.unacceptedPrompt == null) state else state.copy(
        messages = state.messages.filterNot { it.id == "pending:$id" },
        rejectedPrompt = prompt,
    )

    fun receive(state: ChatState, event: SessionEvent): ChatState {
        val response = event.type == "response" && event.command == "prompt" && event.id == id
        val received = state.copy(messages = state.messages.filterNot { it.id == "pending:$id" }).receive(event)
        val hasNativePrompt = received.messages.lastOrNull { it.role == ChatRole.User }
            ?.let { it.id != null && it.id !in previousUsers } == true
        if (hasNativePrompt || response && !event.success) pendingMessage = null
        if (event.hasNativeState) nativeStatus = NativeStatus(received)
        val next = if (response && !event.success) nativeStatus.restore(received).copy(rejectedPrompt = prompt) else received
        val accepted = this.state.value.unacceptedPrompt == null || response && event.success
        val complete = next.phase == ChatPhase.Failed || response && !event.success ||
            accepted && event.type == "snapshot" && !event.data!!.isStreaming && !event.data.isBusy &&
            hasNativePrompt
        mutableState.value = PromptTurnState(if (accepted) null else prompt, complete)
        return next.copy(
            phase = if (!complete && next.phase == ChatPhase.Ready) ChatPhase.Responding else next.phase,
            messages = next.messages + listOfNotNull(pendingMessage),
        )
    }
}
