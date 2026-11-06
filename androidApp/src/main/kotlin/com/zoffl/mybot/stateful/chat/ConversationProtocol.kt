package com.zoffl.mybot.stateful.chat

import com.zoffl.mybot.gateway.runtime.SessionCommand
import com.zoffl.mybot.gateway.runtime.SessionEvent
import com.zoffl.mybot.gateway.runtime.promptCommand
import com.zoffl.mybot.gateway.runtime.receive
import com.zoffl.mybot.gateway.runtime.steerCommand
import com.zoffl.mybot.util.Result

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

sealed interface ConversationProtocolEvent {
    data class Send(val id: String, val prompt: ChatPrompt, val origin: ConversationOrigin) : ConversationProtocolEvent
    data class Steer(val id: String, val prompt: ChatPrompt) : ConversationProtocolEvent
    data class Control(val id: String, val action: ChatControl) : ConversationProtocolEvent
    data class LoadHistory(val id: String) : ConversationProtocolEvent
    data class Native(val event: SessionEvent) : ConversationProtocolEvent
    data class AccessChanged(val required: Boolean) : ConversationProtocolEvent
    data class HistoryWriteFailed(val message: String) : ConversationProtocolEvent
    data class Fail(val message: String) : ConversationProtocolEvent
    data object Close : ConversationProtocolEvent
    data class CleanupFinished(val id: Long) : ConversationProtocolEvent
    data class ControlTimedOut(val id: String) : ConversationProtocolEvent
}

sealed interface ConversationAction {
    data class Enqueue(val command: SessionCommand) : ConversationAction
    data class ResumeDevice(val origin: ConversationOrigin) : ConversationAction
    data class FinishDevice(val id: Long) : ConversationAction
    data class CompleteStartup(val result: Result<Unit, String>) : ConversationAction
    data class CompleteControl(val id: String, val success: Boolean) : ConversationAction
    data object ReleaseDevice : ConversationAction
    data object CloseConnection : ConversationAction
    data object CloseCommands : ConversationAction
    data object CancelScope : ConversationAction
}

data class ConversationTransition(
    val protocol: ConversationProtocol,
    val actions: List<ConversationAction> = emptyList(),
    val accepted: Boolean = false,
)

data class ConversationProtocol(
    val stage: ConversationStage = ConversationStage.Starting,
    val chat: ChatState = ChatState(),
    val turn: PromptTurn? = null,
    val steering: ConversationSteering? = null,
    val control: ConversationControl? = null,
    val nextCleanupId: Long = 1,
) {
    val terminal: Boolean get() = stage == ConversationStage.Failed || stage == ConversationStage.Closed
    val canInstallConnection: Boolean get() = stage == ConversationStage.Starting

    fun published(): ChatState = when (stage) {
        ConversationStage.Starting -> chat.copy(phase = ChatPhase.Starting)
        is ConversationStage.Releasing -> chat.copy(phase = ChatPhase.Responding)
        ConversationStage.Failed -> chat.copy(phase = ChatPhase.Failed)
        ConversationStage.Active, ConversationStage.Closed -> chat
    }

    fun reduce(event: ConversationProtocolEvent): ConversationTransition {
        if (event == ConversationProtocolEvent.Close) return close()
        if (terminal) return ConversationTransition(this)
        return when (event) {
            is ConversationProtocolEvent.Send -> {
                if (stage != ConversationStage.Active || control != null || chat.phase != ChatPhase.Ready || chat.agentBusy ||
                    event.prompt.text.isBlank() && event.prompt.images.isEmpty()) return ConversationTransition(this)
                val pending = PromptTurn(event.id, chat, event.prompt)
                ConversationTransition(copy(chat = pending.start(chat), turn = pending), listOf(
                    ConversationAction.Enqueue(promptCommand(event.id, event.prompt.text, event.prompt.images)),
                    ConversationAction.ResumeDevice(event.origin),
                ), true)
            }
            is ConversationProtocolEvent.Steer -> {
                if (stage != ConversationStage.Active || control != null || steering != null || chat.phase != ChatPhase.Responding || !chat.agentBusy ||
                    event.prompt.text.isBlank() && event.prompt.images.isEmpty()) return ConversationTransition(this)
                ConversationTransition(copy(steering = ConversationSteering(event.id, event.prompt), chat = chat.copy(error = null, rejectedPrompt = null)),
                    listOf(ConversationAction.Enqueue(steerCommand(event.id, event.prompt.text, event.prompt.images))), true)
            }
            is ConversationProtocolEvent.Control -> {
                val allowed = when (event.action) {
                    ChatControl.Stop -> chat.phase == ChatPhase.Responding
                    ChatControl.Clear -> chat.phase == ChatPhase.Ready && !chat.agentBusy && !chat.loadingHistory
                }
                if (stage != ConversationStage.Active || control != null || !allowed) return ConversationTransition(this)
                ConversationTransition(copy(control = ConversationControl(event.id, event.action), chat = chat.copy(pendingControl = event.action, error = null)),
                    listOf(ConversationAction.Enqueue(SessionCommand(event.id, event.action.command))), true)
            }
            is ConversationProtocolEvent.LoadHistory -> {
                val before = chat.historyCursor
                if (stage != ConversationStage.Active || chat.loadingHistory || !chat.hasOlderMessages || control != null || before == null) return ConversationTransition(this)
                ConversationTransition(copy(chat = chat.copy(loadingHistory = true, historyError = null)),
                    listOf(ConversationAction.Enqueue(SessionCommand(event.id, "load_history", before = before))), true)
            }
            is ConversationProtocolEvent.Native -> receive(event.event)
            is ConversationProtocolEvent.AccessChanged -> ConversationTransition(copy(chat = chat.copy(requiresDeviceControlAccess = event.required)))
            is ConversationProtocolEvent.HistoryWriteFailed -> ConversationTransition(copy(chat = chat.copy(loadingHistory = false, historyError = event.message)))
            is ConversationProtocolEvent.Fail -> fail(event.message)
            is ConversationProtocolEvent.CleanupFinished -> {
                val releasing = stage as? ConversationStage.Releasing
                if (releasing == null || releasing.id != event.id) ConversationTransition(this)
                else ConversationTransition(copy(stage = ConversationStage.Active, chat = chat.copy(phase = ChatPhase.Ready)),
                    listOfNotNull(releasing.completion?.let { ConversationAction.CompleteControl(it.id, it.success) }))
            }
            is ConversationProtocolEvent.ControlTimedOut -> {
                val waiting = control?.id ?: (stage as? ConversationStage.Releasing)?.completion?.id
                if (waiting == event.id) fail("The chat control request timed out.") else ConversationTransition(this)
            }
            ConversationProtocolEvent.Close -> close()
        }
    }

    private fun receive(event: SessionEvent): ConversationTransition {
        if (event.type == "fatal") return fail(event.error ?: "The agent session stopped.")
        val completed = control?.takeIf { event.type == "response" && event.id == it.id && event.command == it.action.command }
        if (event.type == "response" && event.command in setOf("abort", "clear") && completed == null) return ConversationTransition(this)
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
        val release = published().phase == ChatPhase.Responding && result.phase == ChatPhase.Ready && stage !is ConversationStage.Releasing
        val actions = buildList {
            if (initialized) add(ConversationAction.CompleteStartup(Result.Success(Unit)))
            if (release) add(ConversationAction.FinishDevice(nextCleanupId))
            else if (completion != null) add(ConversationAction.CompleteControl(completion.id, completion.success))
        }
        return ConversationTransition(copy(
            stage = when {
                release -> ConversationStage.Releasing(nextCleanupId, completion)
                initialized -> ConversationStage.Active
                else -> stage
            },
            chat = result,
            turn = receivedTurn?.turn?.takeUnless { it.state.complete },
            steering = if (completed != null && event.success || completedSteering != null) null else steering,
            control = if (completed != null) null else control,
            nextCleanupId = if (release) nextCleanupId + 1 else nextCleanupId,
        ), actions)
    }

    private fun fail(message: String): ConversationTransition {
        val recovered = turn?.failure(chat) ?: chat
        val failed = recovered.copy(phase = ChatPhase.Failed, agentBusy = false, pendingControl = null, requiresDeviceControlAccess = false,
            error = message, activity = PiActivity.Idle, rejectedPrompt = steering?.prompt ?: recovered.rejectedPrompt)
        return ConversationTransition(copy(stage = ConversationStage.Failed, chat = failed, turn = null, steering = null, control = null),
            pendingControlFailures() + listOf(ConversationAction.ReleaseDevice, ConversationAction.CompleteStartup(Result.Failure(message)), ConversationAction.CloseConnection))
    }

    private fun close(): ConversationTransition {
        if (stage == ConversationStage.Closed) return ConversationTransition(this)
        return ConversationTransition(copy(stage = ConversationStage.Closed, chat = published().copy(pendingControl = null,
            rejectedPrompt = steering?.prompt ?: chat.rejectedPrompt), turn = null, steering = null, control = null),
            pendingControlFailures() + listOf(ConversationAction.CloseCommands, ConversationAction.ReleaseDevice, ConversationAction.CloseConnection, ConversationAction.CancelScope))
    }

    private fun pendingControlFailures(): List<ConversationAction> = listOfNotNull(
        control?.let { ConversationAction.CompleteControl(it.id, false) },
        (stage as? ConversationStage.Releasing)?.completion?.let { ConversationAction.CompleteControl(it.id, false) },
    )
}
