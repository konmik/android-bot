package com.zoffl.mybot.app.ui.chat

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.app.gateway.ChatSessionActivity
import com.zoffl.mybot.app.gateway.ChatSessionRegistry
import com.zoffl.mybot.app.gateway.ChatSessionState
import com.zoffl.mybot.app.gateway.PiMessage
import com.zoffl.mybot.app.gateway.PiMessageRole
import com.zoffl.mybot.app.gateway.PiPromptState
import com.zoffl.mybot.app.gateway.PiSessionState
import com.zoffl.mybot.app.gateway.canSendPrompt
import com.zoffl.mybot.app.gateway.canStopPrompt
import com.zoffl.mybot.app.util.Result
import com.zoffl.mybot.app.util.Stateful
import com.zoffl.mybot.app.util.stateful
import kotlinx.coroutines.flow.StateFlow

const val CHAT_PROJECT = "project"

sealed interface ChatTranscriptState {
    data object Empty : ChatTranscriptState
    data object LoadingFirstMessage : ChatTranscriptState
    data class Messages(
        val items: List<PiMessage>,
        val partial: PiMessage?,
    ) : ChatTranscriptState
}

sealed interface ChatDraftOutcome {
    data object Active : ChatDraftOutcome
    data class Finished(val promptId: String, val failed: Boolean) : ChatDraftOutcome
    data object Disconnected : ChatDraftOutcome
}

data class ChatComposerState(
    val canSend: Boolean,
    val runningPromptId: String?,
    val canStop: Boolean,
    val draftOutcome: ChatDraftOutcome,
)

sealed interface ChatState {
    data object Loading : ChatState
    data class Unavailable(val error: String) : ChatState
    data class Ready(
        val transcript: ChatTranscriptState,
        val errorBanner: String?,
        val composer: ChatComposerState,
    ) : ChatState
}

class ChatViewModel(
    registry: ChatSessionRegistry,
    savedState: SavedStateHandle,
) : ViewModel() {
    private val session = registry.session(savedState.get<String>(CHAT_PROJECT)!!)
    private val stateful: Stateful<ChatState> = stateful(
        scope = viewModelScope,
        initial = toChatState(session.state.value),
        reduce = { toChatState(it) },
        combined = session.state,
    )
    val state: StateFlow<ChatState> = stateful.state

    suspend fun submitPrompt(message: String): Result<String, String> =
        session.submitPrompt(message)

    suspend fun requestStopPrompt(promptId: String): Result<Unit, String> =
        session.requestStopPrompt(promptId)
}

private fun toChatState(sessionState: ChatSessionState): ChatState = when (sessionState) {
    ChatSessionState.Loading, ChatSessionState.Opening -> ChatState.Loading
    is ChatSessionState.OpenFailed -> ChatState.Unavailable(sessionState.error)
    is ChatSessionState.Disconnected -> toDisconnectedState(sessionState)
    is ChatSessionState.Ready -> toConnectedState(sessionState)
}

private fun toDisconnectedState(disconnected: ChatSessionState.Disconnected): ChatState {
    val session = disconnected.session ?: return ChatState.Unavailable(disconnected.error)
    return ChatState.Ready(
        transcript = toTranscriptState(session),
        errorBanner = disconnected.error,
        composer = ChatComposerState(
            canSend = false,
            runningPromptId = null,
            canStop = false,
            draftOutcome = ChatDraftOutcome.Disconnected,
        ),
    )
}

private fun toConnectedState(ready: ChatSessionState.Ready): ChatState.Ready {
    val session = ready.session
    return ChatState.Ready(
        transcript = toTranscriptState(session),
        errorBanner = connectedErrorBanner(session, ready.activity),
        composer = ChatComposerState(
            canSend = ready.canSendPrompt(),
            runningPromptId = (session.prompt as? PiPromptState.Running)?.id,
            canStop = ready.canStopPrompt(),
            draftOutcome = toDraftOutcome(session.prompt),
        ),
    )
}

private fun toTranscriptState(session: PiSessionState): ChatTranscriptState {
    val items = session.messages.filter { it.role != PiMessageRole.System && it.hasVisibleContent() }
    val partial = session.partial?.takeIf { it.hasVisibleContent() }
    return when {
        items.isNotEmpty() || partial != null -> ChatTranscriptState.Messages(items, partial)
        session.busy -> ChatTranscriptState.LoadingFirstMessage
        else -> ChatTranscriptState.Empty
    }
}

private fun connectedErrorBanner(session: PiSessionState, activity: ChatSessionActivity): String? {
    val error = when (activity) {
        is ChatSessionActivity.SendError -> activity.message
        is ChatSessionActivity.CancelError -> activity.message
        ChatSessionActivity.Idle,
        ChatSessionActivity.Sending,
        is ChatSessionActivity.PendingPrompt,
        is ChatSessionActivity.Cancelling -> (session.prompt as? PiPromptState.Finished)?.error
    }
    val lastMessageError = session.messages.lastOrNull { it.role != PiMessageRole.System }?.errorMessage
    return error?.takeUnless { it == lastMessageError }
}

private fun toDraftOutcome(prompt: PiPromptState?): ChatDraftOutcome = when (prompt) {
    is PiPromptState.Finished -> ChatDraftOutcome.Finished(prompt.id, failed = prompt.error != null)
    is PiPromptState.Running, is PiPromptState.Stopping, null -> ChatDraftOutcome.Active
}

private fun PiMessage.hasVisibleContent(): Boolean = parts.isNotEmpty() || errorMessage != null
