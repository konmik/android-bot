package com.zoffl.mybot.stateful.chat

import com.zoffl.mybot.gateway.runtime.SessionEvent
import com.zoffl.mybot.gateway.runtime.receive

data class ConversationControlResult(val id: String, val success: Boolean)

data class ConversationSteering(val id: String, val prompt: ChatPrompt)

data class ConversationControl(val id: String, val action: ChatControl)

sealed interface ConversationStage {
    data object Starting : ConversationStage
    data object Active : ConversationStage
    data class Releasing(val id: Long, val completion: ConversationControlResult? = null) : ConversationStage
    data object Failed : ConversationStage
    data object Closed : ConversationStage
}

data class ConversationState(
    val stage: ConversationStage = ConversationStage.Starting,
    val chat: ChatState = ChatState(),
    val turn: PromptTurn? = null,
    val steering: ConversationSteering? = null,
    val control: ConversationControl? = null,
    val nextCleanupId: Long = 1,
    val nextCommandId: Long = 1,
    val diagnosticTail: String = "",
) {
    val terminal: Boolean get() = stage == ConversationStage.Failed || stage == ConversationStage.Closed
    val canInstallConnection: Boolean get() = stage == ConversationStage.Starting

    fun advanceCommandId(): ConversationState = if (terminal) this else copy(nextCommandId = nextCommandId + 1)

    fun appendDiagnostic(line: String): ConversationState =
        if (terminal) this else copy(diagnosticTail = (diagnosticTail + line + '\n').takeLast(4096))

    fun send(id: String, prompt: ChatPrompt): ConversationState {
        if (stage != ConversationStage.Active || control != null || chat.phase != ChatPhase.Ready || chat.agentBusy ||
            prompt.text.isBlank() && prompt.images.isEmpty()) return this
        val pending = PromptTurn(id, chat, prompt)
        return copy(chat = pending.start(chat), turn = pending)
    }

    fun steer(id: String, prompt: ChatPrompt): ConversationState {
        if (stage != ConversationStage.Active || control != null || steering != null || chat.phase != ChatPhase.Responding || !chat.agentBusy ||
            prompt.text.isBlank() && prompt.images.isEmpty()) return this
        return copy(steering = ConversationSteering(id, prompt), chat = chat.copy(error = null, rejectedPrompt = null))
    }

    fun requestControl(id: String, action: ChatControl): ConversationState {
        val allowed = when (action) {
            ChatControl.Stop -> chat.phase == ChatPhase.Responding
            ChatControl.Clear -> chat.phase == ChatPhase.Ready && !chat.agentBusy && !chat.loadingHistory
        }
        if (stage != ConversationStage.Active || control != null || !allowed) return this
        return copy(control = ConversationControl(id, action), chat = chat.copy(pendingControl = action, error = null))
    }

    fun loadHistory(): ConversationState {
        if (stage != ConversationStage.Active || chat.loadingHistory || !chat.hasOlderMessages || control != null || chat.historyCursor == null) return this
        return copy(chat = chat.copy(loadingHistory = true, historyError = null))
    }

    fun accessChanged(required: Boolean): ConversationState = if (terminal) this
        else copy(chat = chat.copy(requiresDeviceControlAccess = required))

    fun historyWriteFailed(message: String): ConversationState = if (terminal) this
        else copy(chat = chat.copy(loadingHistory = false, historyError = message))

    fun cleanupFinished(id: Long): ConversationState {
        val releasing = stage as? ConversationStage.Releasing
        return if (releasing == null || releasing.id != id) this
        else copy(stage = ConversationStage.Active, chat = chat.copy(phase = ChatPhase.Ready))
    }

    fun controlTimedOut(id: String): ConversationState {
        if (terminal) return this
        val waiting = control?.id ?: (stage as? ConversationStage.Releasing)?.completion?.id
        return if (waiting == id) fail("The chat control request timed out.") else this
    }

    fun receive(event: SessionEvent): ConversationState {
        if (terminal) return this
        if (event.type == "fatal") return fail(event.error ?: "The agent session stopped.")
        val completed = control?.takeIf { event.type == "response" && event.id == it.id && event.command == it.action.command }
        if (event.type == "response" && event.command in setOf("abort", "clear") && completed == null) return this
        if (stage == ConversationStage.Starting && event.type == "response" && !event.success) return fail(event.error ?: "Could not connect to the session.")
        val initialized = stage == ConversationStage.Starting && event.type == "response" && event.command == "get_messages" && event.success
        val pendingTurn = if (completed != null && event.success) null else turn
        val receivedTurn = pendingTurn?.receive(chat, event)
        val received = receivedTurn?.chat ?: chat.receive(event)
        val completedSteering = steering?.takeIf { event.type == "response" && event.command == "steer" && event.id == it.id }
        val steered = if (completedSteering != null && !event.success) received.copy(rejectedPrompt = completedSteering.prompt) else received
        val nextChat = if (completed != null) steered.copy(pendingControl = null,
            rejectedPrompt = if (event.success && completed.action == ChatControl.Clear) null else steered.rejectedPrompt) else steered
        val result = when {
            initialized -> nextChat.copy(phase = if (event.data?.isStreaming == true || event.data?.isBusy == true) ChatPhase.Responding else ChatPhase.Ready)
            stage == ConversationStage.Starting -> nextChat.copy(phase = ChatPhase.Starting)
            else -> nextChat
        }
        val completion = completed?.let { ConversationControlResult(it.id, event.success) }
        val release = chat.phase == ChatPhase.Responding && result.phase == ChatPhase.Ready && stage !is ConversationStage.Releasing
        return copy(
            stage = when {
                release -> ConversationStage.Releasing(nextCleanupId, completion)
                initialized -> ConversationStage.Active
                else -> stage
            },
            chat = if (release) result.copy(phase = ChatPhase.Responding) else result,
            turn = receivedTurn?.turn?.takeUnless { it.state.complete },
            steering = if (completed != null && event.success || completedSteering != null) null else steering,
            control = if (completed != null) null else control,
            nextCleanupId = if (release) nextCleanupId + 1 else nextCleanupId,
        )
    }

    fun fail(message: String): ConversationState {
        if (terminal) return this
        val recovered = turn?.failure(chat) ?: chat
        val failed = recovered.copy(phase = ChatPhase.Failed, agentBusy = false, pendingControl = null, requiresDeviceControlAccess = false,
            error = message, activity = PiActivity.Idle, rejectedPrompt = steering?.prompt ?: recovered.rejectedPrompt)
        return copy(stage = ConversationStage.Failed, chat = failed, turn = null, steering = null, control = null)
    }

    fun close(): ConversationState {
        if (stage == ConversationStage.Closed) return this
        return copy(stage = ConversationStage.Closed, chat = chat.copy(pendingControl = null,
            rejectedPrompt = steering?.prompt ?: chat.rejectedPrompt), turn = null, steering = null, control = null)
    }
}
