package com.zoffl.mybot.app.ui.chat

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.app.gateway.ChatSessionActivity
import com.zoffl.mybot.app.gateway.ChatSessionRegistry
import com.zoffl.mybot.app.gateway.ChatSessionState
import com.zoffl.mybot.app.gateway.PiMessage
import com.zoffl.mybot.app.gateway.PiMessagePart
import com.zoffl.mybot.app.gateway.PiMessageRole
import com.zoffl.mybot.app.gateway.PiPromptState
import com.zoffl.mybot.app.gateway.PiSessionState
import com.zoffl.mybot.app.util.Result
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

const val CHAT_PROJECT = "project"

private const val MISSING_PROJECT_ERROR = "Project is missing."

sealed interface ChatMessageAuthor {
    data object User : ChatMessageAuthor
    data object Assistant : ChatMessageAuthor
    data class Tool(val name: String?) : ChatMessageAuthor
    data object Other : ChatMessageAuthor
}

sealed interface ChatMessagePart {
    data class Text(val text: String) : ChatMessagePart
    data class ToolCall(val name: String) : ChatMessagePart
    data object Image : ChatMessagePart
}

data class ChatMessageItem(
    val author: ChatMessageAuthor,
    val parts: List<ChatMessagePart>,
    val errorMessage: String?,
)

sealed interface ChatTranscriptState {
    data object Empty : ChatTranscriptState
    data object LoadingFirstMessage : ChatTranscriptState
    data class Messages(
        val items: List<ChatMessageItem>,
        val partial: ChatMessageItem?,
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
)

sealed interface ChatState {
    data object Loading : ChatState
    data class Unavailable(val error: String) : ChatState
    data class Ready(
        val project: String,
        val transcript: ChatTranscriptState,
        val errorBanner: String?,
        val composer: ChatComposerState,
        val draftOutcome: ChatDraftOutcome,
    ) : ChatState
}

class ChatViewModel(
    private val registry: ChatSessionRegistry,
    private val savedState: SavedStateHandle,
) : ViewModel() {
    private val mutableState = MutableStateFlow<ChatState>(
        savedState.get<String>(CHAT_PROJECT)?.let { project ->
            chatState(project, registry.session(project).state.value)
        } ?: ChatState.Unavailable(MISSING_PROJECT_ERROR),
    )
    val state = mutableState.asStateFlow()

    init {
        val project = savedState.get<String>(CHAT_PROJECT)
        if (project != null) {
            val session = registry.session(project)
            viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
                session.state.collect { sessionState ->
                    mutableState.update { chatState(project, sessionState) }
                }
            }
            viewModelScope.launch {
                val result = session.open()
                if (result is Result.Failure) {
                    mutableState.update { current ->
                        if (current is ChatState.Loading) ChatState.Unavailable(result.error) else current
                    }
                }
            }
        }
    }

    suspend fun submitPrompt(project: String, message: String): Result<String, String> {
        val boundProject = savedState.get<String>(CHAT_PROJECT)
            ?: return Result.Failure(MISSING_PROJECT_ERROR)
        if (boundProject != project) return Result.Failure(MISSING_PROJECT_ERROR)
        return registry.session(boundProject).submitPrompt(message)
    }

    suspend fun requestStopPrompt(project: String, promptId: String): Result<Unit, String> {
        val boundProject = savedState.get<String>(CHAT_PROJECT)
            ?: return Result.Failure(MISSING_PROJECT_ERROR)
        if (boundProject != project) return Result.Failure(MISSING_PROJECT_ERROR)
        return registry.session(boundProject).requestStopPrompt(promptId)
    }
}

private fun chatState(project: String, sessionState: ChatSessionState): ChatState = when (sessionState) {
    ChatSessionState.Loading, ChatSessionState.Opening -> ChatState.Loading
    is ChatSessionState.OpenFailed -> ChatState.Unavailable(sessionState.error)
    is ChatSessionState.Disconnected -> disconnectedState(project, sessionState)
    is ChatSessionState.Ready -> connectedState(project, sessionState)
}

private fun disconnectedState(project: String, disconnected: ChatSessionState.Disconnected): ChatState {
    val session = disconnected.session ?: return ChatState.Unavailable(disconnected.error)
    return ChatState.Ready(
        project = project,
        transcript = transcriptState(session),
        errorBanner = disconnected.error,
        composer = ChatComposerState(canSend = false, runningPromptId = null),
        draftOutcome = ChatDraftOutcome.Disconnected,
    )
}

private fun connectedState(project: String, ready: ChatSessionState.Ready): ChatState.Ready {
    val session = ready.session
    return ChatState.Ready(
        project = project,
        transcript = transcriptState(session),
        errorBanner = connectedErrorBanner(session, ready.activity),
        composer = ChatComposerState(
            canSend = !session.busy && ready.activity.allowsSend(),
            runningPromptId = (session.prompt as? PiPromptState.Running)?.id,
        ),
        draftOutcome = draftOutcome(session.prompt),
    )
}

private fun transcriptState(session: PiSessionState): ChatTranscriptState {
    val items = session.messages
        .filter { it.role != PiMessageRole.System }
        .mapNotNull { it.toChatMessageItem() }
    val partial = session.partial?.toChatMessageItem()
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

private fun draftOutcome(prompt: PiPromptState?): ChatDraftOutcome = when (prompt) {
    is PiPromptState.Finished -> ChatDraftOutcome.Finished(prompt.id, failed = prompt.error != null)
    is PiPromptState.Running, is PiPromptState.Stopping, null -> ChatDraftOutcome.Active
}

private fun ChatSessionActivity.allowsSend(): Boolean = when (this) {
    ChatSessionActivity.Idle,
    is ChatSessionActivity.SendError,
    is ChatSessionActivity.CancelError -> true
    ChatSessionActivity.Sending,
    is ChatSessionActivity.PendingPrompt,
    is ChatSessionActivity.Cancelling -> false
}

private fun PiMessage.toChatMessageItem(): ChatMessageItem? {
    val mappedParts = parts.map { part ->
        when (part) {
            is PiMessagePart.Text -> ChatMessagePart.Text(part.text)
            is PiMessagePart.ToolCall -> ChatMessagePart.ToolCall(part.name)
            PiMessagePart.Image -> ChatMessagePart.Image
        }
    }
    if (mappedParts.isEmpty() && errorMessage == null) return null
    val author = when (val messageRole = role) {
        PiMessageRole.User -> ChatMessageAuthor.User
        PiMessageRole.Assistant -> ChatMessageAuthor.Assistant
        is PiMessageRole.ToolResult -> ChatMessageAuthor.Tool(messageRole.toolName)
        PiMessageRole.System, PiMessageRole.Other -> ChatMessageAuthor.Other
    }
    return ChatMessageItem(author = author, parts = mappedParts, errorMessage = errorMessage)
}
