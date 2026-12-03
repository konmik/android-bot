package com.zoffl.mybot.app.ui.chat

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.app.gateway.pi.PiMessage
import com.zoffl.mybot.app.gateway.pi.PiMessageRole
import com.zoffl.mybot.app.gateway.pi.PiPromptState
import com.zoffl.mybot.app.gateway.pi.PiSessionState
import com.zoffl.mybot.app.stateful.ChatSessionRepository
import com.zoffl.mybot.app.stateful.ChatSessionState
import com.zoffl.mybot.app.util.Result
import com.zoffl.mybot.app.util.Stateful
import com.zoffl.mybot.app.util.stateful
import kotlinx.coroutines.flow.StateFlow

const val CHAT_PROJECT_KEY = "project"

sealed interface ChatTranscriptState {
    data object Empty : ChatTranscriptState
    data object LoadingFirstMessage : ChatTranscriptState
    data class Messages(val items: List<PiMessage>) : ChatTranscriptState
}

sealed interface ChatPromptOutcome {
    data object Pending : ChatPromptOutcome
    data class Finished(val promptId: String, val failed: Boolean) : ChatPromptOutcome
    data object Disconnected : ChatPromptOutcome
}

data class ChatComposerState(
    val canSend: Boolean,
    val runningPromptId: String?,
    val canStop: Boolean,
    val promptOutcome: ChatPromptOutcome,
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
    sessionRepository: ChatSessionRepository,
    savedState: SavedStateHandle,
) : ViewModel() {
    private val session = sessionRepository.getOrCreate(savedState.get<String>(CHAT_PROJECT_KEY)!!)
    private val stateful: Stateful<ChatState> = stateful(
        scope = viewModelScope,
        initial = toChatState(session.state.value),
        reduce = { toChatState(it) },
        combined = session.state,
    )
    val state: StateFlow<ChatState> = stateful.state

    suspend fun submitPrompt(message: String): Result<String, String> =
        session.submitPrompt(message)

    suspend fun stopPrompt(promptId: String): Result<Unit, String> =
        session.stopPrompt(promptId)
}

private fun toChatState(sessionState: ChatSessionState): ChatState = when (sessionState) {
    ChatSessionState.Loading -> ChatState.Loading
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
            promptOutcome = ChatPromptOutcome.Disconnected,
        ),
    )
}

private fun toConnectedState(ready: ChatSessionState.Ready): ChatState.Ready {
    val session = ready.session
    return ChatState.Ready(
        transcript = toTranscriptState(session),
        errorBanner = connectedErrorBanner(session, ready.commandError),
        composer = ChatComposerState(
            canSend = !session.isBusy,
            runningPromptId = (session.prompt as? PiPromptState.Running)?.id,
            canStop = session.prompt is PiPromptState.Running,
            promptOutcome = toPromptOutcome(session.prompt),
        ),
    )
}

private fun toTranscriptState(session: PiSessionState): ChatTranscriptState {
    val items = session.messages.filter { it.role != PiMessageRole.System && it.hasVisibleContent() }
    return when {
        items.isNotEmpty() -> ChatTranscriptState.Messages(items)
        session.isBusy -> ChatTranscriptState.LoadingFirstMessage
        else -> ChatTranscriptState.Empty
    }
}

private fun connectedErrorBanner(session: PiSessionState, commandError: String?): String? {
    val error = commandError ?: (session.prompt as? PiPromptState.Finished)?.error ?: return null
    return error.takeUnless { it == lastNonSystemError(session.messages) }
}

private fun lastNonSystemError(messages: List<PiMessage>): String? =
    messages.lastOrNull { it.role != PiMessageRole.System }?.errorMessage

private fun toPromptOutcome(prompt: PiPromptState?): ChatPromptOutcome =
    if (prompt is PiPromptState.Finished) {
        ChatPromptOutcome.Finished(prompt.id, failed = prompt.error != null)
    } else {
        ChatPromptOutcome.Pending
    }

private fun PiMessage.hasVisibleContent(): Boolean = parts.isNotEmpty() || errorMessage != null
