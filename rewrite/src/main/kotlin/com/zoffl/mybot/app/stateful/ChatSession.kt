package com.zoffl.mybot.app.stateful

import com.zoffl.mybot.app.BuildConfig
import com.zoffl.mybot.app.gateway.PiGateway
import com.zoffl.mybot.app.gateway.PiPromptState
import com.zoffl.mybot.app.gateway.PiSessionState
import com.zoffl.mybot.app.gateway.PiSessionsState
import com.zoffl.mybot.app.gateway.ProjectStorage
import com.zoffl.mybot.app.gateway.projectChatDirectory
import com.zoffl.mybot.app.util.AppDispatchers
import com.zoffl.mybot.app.util.Result
import com.zoffl.mybot.app.util.Stateful
import com.zoffl.mybot.app.util.captureResult
import com.zoffl.mybot.app.util.flatMap
import com.zoffl.mybot.app.util.stateful
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

private val COMMAND_TIMEOUT = BuildConfig.PI_RPC_TIMEOUT_SECONDS.seconds
private const val BLANK_MESSAGE_ERROR = "Enter a message."
private const val OPEN_FAILED_ERROR = "Could not open the chat."
private const val SEND_FAILED_ERROR = "Could not send the message."
private const val STOP_FAILED_ERROR = "Could not stop the response."
private const val OPEN_TIMED_OUT_ERROR = "Opening the chat timed out."
private const val COMMAND_TIMED_OUT_ERROR = "Pi did not reply in time."

sealed interface ChatSessionState {
    data object Loading : ChatSessionState
    data class OpenFailed(val error: String) : ChatSessionState
    data class Ready(
        val session: PiSessionState,
        val error: String? = null,
    ) : ChatSessionState
    data class Disconnected(
        val error: String,
        val session: PiSessionState? = null,
    ) : ChatSessionState
}

class ChatSessionRegistry(
    private val storage: ProjectStorage,
    private val pi: PiGateway,
    private val dispatchers: AppDispatchers,
) {
    private val sessions = ConcurrentHashMap<String, ChatSession>()

    fun session(project: String): ChatSession =
        sessions.computeIfAbsent(project) { ChatSession(project, storage, pi, dispatchers) }
}

class ChatSession(
    private val project: String,
    private val storage: ProjectStorage,
    private val pi: PiGateway,
    dispatchers: AppDispatchers,
) {
    private val scope = CoroutineScope(dispatchers.io)
    private val stateful: Stateful<ChatSessionState> = stateful(
        scope = scope,
        initial = deriveChatSessionState(ChatSessionState.Loading, pi.state.value, projectChatDirectory(project)),
        reduce = { sessions -> deriveChatSessionState(this, sessions, projectChatDirectory(project)) },
        combined = pi.state,
    )
    val state: StateFlow<ChatSessionState> = stateful.state

    init {
        scope.launch { openChat() }
    }

    suspend fun submitPrompt(message: String): Result<String, String> {
        if (message.isBlank()) {
            stateful.update {
                if (this is ChatSessionState.Ready) copy(error = BLANK_MESSAGE_ERROR) else this
            }
            return Result.Failure(BLANK_MESSAGE_ERROR)
        }
        var outcome: Result<String, String>? = null
        scope.launch {
            val result = captureResult({ it.message ?: SEND_FAILED_ERROR }) {
                withTimeoutOrNull(COMMAND_TIMEOUT) { pi.prompt(projectChatDirectory(project), message) }
                    ?: Result.Failure(COMMAND_TIMED_OUT_ERROR)
            }.flatMap { it }
            stateful.update {
                when (this) {
                    is ChatSessionState.Ready -> when (result) {
                        is Result.Success -> copy(error = null)
                        is Result.Failure -> if (session.busy) this else copy(error = result.error)
                    }
                    else -> this
                }
            }
            outcome = result
        }.join()
        return outcome ?: throw CancellationException("Chat session closed.")
    }

    suspend fun requestStopPrompt(promptId: String): Result<Unit, String> {
        var outcome: Result<Unit, String>? = null
        scope.launch {
            val result = captureResult({ it.message ?: STOP_FAILED_ERROR }) {
                withTimeoutOrNull(COMMAND_TIMEOUT) { pi.cancelPrompt(projectChatDirectory(project), promptId) }
                    ?: Result.Failure(COMMAND_TIMED_OUT_ERROR)
            }.flatMap { it }
            stateful.update {
                if (this is ChatSessionState.Ready && session.prompt == PiPromptState.Running(promptId)) {
                    when (result) {
                        is Result.Success -> copy(error = null)
                        is Result.Failure -> copy(error = result.error)
                    }
                } else {
                    this
                }
            }
            outcome = result
        }.join()
        return outcome ?: throw CancellationException("Chat session closed.")
    }

    private suspend fun openChat() {
        val result = captureResult({ it.message ?: OPEN_FAILED_ERROR }) {
            withTimeoutOrNull(COMMAND_TIMEOUT) {
                storage.openChatDirectory(project).flatMap { openedDirectory ->
                    pi.openSession(openedDirectory)
                }
            } ?: Result.Failure(OPEN_TIMED_OUT_ERROR)
        }.flatMap { it }
        if (result is Result.Failure) {
            stateful.update {
                if (this == ChatSessionState.Loading) ChatSessionState.OpenFailed(result.error) else this
            }
        }
    }
}

private fun deriveChatSessionState(
    current: ChatSessionState,
    sessions: PiSessionsState,
    directory: String,
): ChatSessionState {
    val piSession = sessions.byDirectory[directory]
    val error = sessions.error
    return when {
        error != null -> ChatSessionState.Disconnected(error, piSession)
        piSession != null -> ChatSessionState.Ready(
            session = piSession,
            error = (current as? ChatSessionState.Ready)?.let { retainError(it, piSession) },
        )
        current is ChatSessionState.OpenFailed -> current
        else -> ChatSessionState.Loading
    }
}

private fun retainError(previous: ChatSessionState.Ready, next: PiSessionState): String? =
    previous.error?.takeIf {
        next.sessionId == previous.session.sessionId && next.prompt == previous.session.prompt
    }
