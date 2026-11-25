package com.zoffl.mybot.app.ui.chat

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.app.gateway.PiGateway
import com.zoffl.mybot.app.gateway.PiMessage
import com.zoffl.mybot.app.gateway.PiSessionsState
import com.zoffl.mybot.app.gateway.ProjectStorage
import com.zoffl.mybot.app.util.Result
import com.zoffl.mybot.app.util.getOrElse
import com.zoffl.mybot.app.util.map
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

const val CHAT_PROJECT = "project"

sealed interface ChatState {
    data object Loading : ChatState
    data class Unavailable(val error: String) : ChatState
    data class Ready(
        val directory: String,
        val messages: List<PiMessage>,
        val partial: PiMessage?,
        val busy: Boolean,
        val connectionError: String?,
        val sendError: String?,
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
        viewModelScope.launch {
            val directory = openChat(project).getOrElse { error ->
                mutableState.update { ChatState.Unavailable(error) }
                return@launch
            }
            pi.state.collect { sessions ->
                mutableState.update { current ->
                    chatState(directory, sessions, (current as? ChatState.Ready)?.sendError)
                }
            }
        }
    }

    suspend fun send(directory: String, message: String): Result<Unit, String> {
        if (message.isBlank()) return Result.Failure("Enter a message.")
        updateSendError(directory, null)
        val result = pi.prompt(directory, message)
        if (result is Result.Failure) {
            updateSendError(directory, result.error)
        }
        return result
    }

    private suspend fun openChat(project: String?): Result<String, String> {
        if (project == null) return Result.Failure("No project was selected.")
        val directory = storage.openChatDirectory(project).getOrElse { return Result.Failure(it) }
        return pi.openSession(directory).map { directory }
    }

    private fun updateSendError(directory: String, error: String?) {
        mutableState.update { current ->
            if (current is ChatState.Ready && current.directory == directory) {
                current.copy(sendError = error)
            } else {
                current
            }
        }
    }
}

private fun chatState(directory: String, sessions: PiSessionsState, sendError: String?): ChatState {
    val session = sessions.byDirectory[directory]
    return when {
        session != null -> ChatState.Ready(
            directory = directory,
            messages = session.messages.filter { it.role != "system" },
            partial = session.partial,
            busy = session.busy,
            connectionError = sessions.error,
            sendError = sendError,
        )
        sessions.error != null -> ChatState.Unavailable(sessions.error)
        else -> ChatState.Loading
    }
}
