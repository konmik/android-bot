package com.zoffl.mybot.app.ui.chat

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.app.gateway.PiGateway
import com.zoffl.mybot.app.gateway.PiMessage
import com.zoffl.mybot.app.gateway.PiPromptState
import com.zoffl.mybot.app.gateway.PiSessionsState
import com.zoffl.mybot.app.gateway.ProjectStorage
import com.zoffl.mybot.app.gateway.projectChatDirectory
import com.zoffl.mybot.app.util.Result
import com.zoffl.mybot.app.util.getOrElse
import com.zoffl.mybot.app.util.map
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

const val CHAT_PROJECT = "project"

data class ChatCommandError(val message: String, val promptId: String?)

sealed interface ChatState {
    data object Loading : ChatState
    data class Unavailable(val error: String) : ChatState
    data class Ready(
        val directory: String,
        val messages: List<PiMessage>,
        val partial: PiMessage?,
        val busy: Boolean,
        val prompt: PiPromptState?,
        val connectionError: String?,
        val commandError: ChatCommandError?,
    ) : ChatState
}

class ChatViewModel(
    private val storage: ProjectStorage,
    private val pi: PiGateway,
    savedState: SavedStateHandle,
) : ViewModel() {
    private val mutableState = MutableStateFlow<ChatState>(ChatState.Loading)
    val state = mutableState.asStateFlow()

    init {
        val project = savedState.get<String>(CHAT_PROJECT)
        if (project == null) {
            mutableState.value = ChatState.Unavailable("Project is missing.")
        } else {
            val directory = projectChatDirectory(project)
            mutableState.value = chatState(directory, pi.state.value, null)
            viewModelScope.launch {
                pi.state.collect { sessions ->
                    mutableState.update { current ->
                        if (current is ChatState.Unavailable) current
                        else chatState(directory, sessions, (current as? ChatState.Ready)?.commandError)
                    }
                }
            }
            viewModelScope.launch {
                if (directory in pi.state.value.byDirectory) return@launch
                openChat(project).getOrElse { error ->
                    mutableState.update { ChatState.Unavailable(error) }
                    return@launch
                }
            }
        }
    }

    suspend fun send(directory: String, message: String): Result<String, String> {
        if (message.isBlank()) return Result.Failure("Enter a message.")
        updateCommandError(directory, null)
        val result = pi.prompt(directory, message)
        if (result is Result.Failure) {
            updateCommandError(directory, result.error)
        }
        return result
    }

    suspend fun stopPrompt(directory: String, promptId: String) {
        updateCommandError(directory, null, promptId)
        val result = pi.cancelPrompt(directory, promptId)
        if (result is Result.Failure) {
            updateCommandError(directory, result.error, promptId)
        }
    }

    private suspend fun openChat(project: String): Result<String, String> {
        val directory = storage.openChatDirectory(project).getOrElse { return Result.Failure(it) }
        return pi.openSession(directory).map { directory }
    }

    private fun updateCommandError(directory: String, error: String?, promptId: String? = null) {
        mutableState.update { current ->
            if (current !is ChatState.Ready || current.directory != directory) return@update current
            if (promptId != null && current.prompt.activeId() != promptId) return@update current
            current.copy(commandError = error?.let { ChatCommandError(it, promptId) })
        }
    }
}

private fun chatState(directory: String, sessions: PiSessionsState, commandError: ChatCommandError?): ChatState {
    val session = sessions.byDirectory[directory]
    return when {
        session != null -> ChatState.Ready(
            directory = directory,
            messages = session.messages.filter { it.role != "system" },
            partial = session.partial,
            busy = session.busy,
            prompt = session.prompt,
            connectionError = sessions.error,
            commandError = commandError?.takeIf { it.promptId == null || it.promptId == session.prompt.activeId() },
        )
        sessions.error != null -> ChatState.Unavailable(sessions.error)
        else -> ChatState.Loading
    }
}

private fun PiPromptState?.activeId(): String? = when (this) {
    is PiPromptState.Running -> id
    is PiPromptState.Stopping -> id
    is PiPromptState.Finished, null -> null
}
