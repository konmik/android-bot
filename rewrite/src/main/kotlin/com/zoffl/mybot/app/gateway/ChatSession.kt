package com.zoffl.mybot.app.gateway

import com.zoffl.mybot.app.BuildConfig
import com.zoffl.mybot.app.util.AppDispatchers
import com.zoffl.mybot.app.util.Result
import com.zoffl.mybot.app.util.captureResult
import com.zoffl.mybot.app.util.flatMap
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

private val COMMAND_TIMEOUT = BuildConfig.PI_RPC_TIMEOUT_SECONDS.seconds
private const val BLANK_MESSAGE_ERROR = "Enter a message."
private const val COMMAND_IN_PROGRESS_ERROR = "A request is already in progress."
private const val CHAT_NOT_READY_ERROR = "Chat is not ready."
private const val OPEN_TIMED_OUT_ERROR = "Opening the chat timed out."
private const val COMMAND_TIMED_OUT_ERROR = "Pi did not reply in time."

sealed interface ChatSessionActivity {
    data object Idle : ChatSessionActivity
    data object Sending : ChatSessionActivity
    data class PendingPrompt(val promptId: String) : ChatSessionActivity
    data class Cancelling(val promptId: String) : ChatSessionActivity
    data class SendError(val message: String) : ChatSessionActivity
    data class CancelError(val promptId: String, val message: String) : ChatSessionActivity
}

sealed interface ChatSessionState {
    data object Loading : ChatSessionState
    data object Opening : ChatSessionState
    data class OpenFailed(val error: String) : ChatSessionState
    data class Ready(
        val session: PiSessionState,
        val activity: ChatSessionActivity,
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
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val mutableState = MutableStateFlow<ChatSessionState>(
        applyPiSessions(ChatSessionState.Loading, pi.state.value, projectChatDirectory(project)),
    )
    val state = mutableState.asStateFlow()

    init {
        val directory = projectChatDirectory(project)
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            pi.state.collect { sessions ->
                mutableState.update { current -> applyPiSessions(current, sessions, directory) }
            }
        }
    }

    suspend fun open(): Result<Unit, String> {
        val previous = mutableState.getAndUpdate { current ->
            when (current) {
                ChatSessionState.Loading, is ChatSessionState.OpenFailed -> ChatSessionState.Opening
                else -> current
            }
        }
        when (previous) {
            is ChatSessionState.Ready -> return Result.Success(Unit)
            is ChatSessionState.Disconnected -> return Result.Failure(previous.error)
            ChatSessionState.Opening -> return Result.Failure(COMMAND_IN_PROGRESS_ERROR)
            ChatSessionState.Loading, is ChatSessionState.OpenFailed -> Unit
        }
        val reply = Channel<Result<Unit, String>>(1)
        scope.launch {
            var finished = false
            try {
                val opened = captureResult({ it.message ?: OPEN_TIMED_OUT_ERROR }) {
                    withTimeoutOrNull(COMMAND_TIMEOUT) {
                        storage.openChatDirectory(project).flatMap { directory ->
                            pi.openSession(directory)
                        }
                    } ?: Result.Failure(OPEN_TIMED_OUT_ERROR)
                }.flatMap { it }
                val outcome = finalizeOpening(opened)
                finished = true
                reply.trySend(outcome)
            } finally {
                if (!finished) {
                    mutableState.update { current ->
                        if (current == ChatSessionState.Opening) ChatSessionState.Loading else current
                    }
                }
                reply.close()
            }
        }
        return reply.receiveCatching().getOrNull() ?: throw CancellationException("Chat session closed.")
    }

    suspend fun submitPrompt(message: String): Result<String, String> {
        if (message.isBlank()) {
            val previous = mutableState.getAndUpdate { current ->
                if (current is ChatSessionState.Ready && current.canAcceptPrompt()) {
                    current.copy(activity = ChatSessionActivity.SendError(BLANK_MESSAGE_ERROR))
                } else {
                    current
                }
            }
            return rejectionReason(previous) ?: Result.Failure(BLANK_MESSAGE_ERROR)
        }
        val previous = mutableState.getAndUpdate { current ->
            if (current is ChatSessionState.Ready && current.canAcceptPrompt()) {
                current.copy(activity = ChatSessionActivity.Sending)
            } else {
                current
            }
        }
        rejectionReason(previous)?.let { return it }
        val directory = projectChatDirectory(project)
        val reply = Channel<Result<String, String>>(1)
        scope.launch {
            var finished = false
            try {
                val result = captureResult({ it.message ?: COMMAND_TIMED_OUT_ERROR }) {
                    withTimeoutOrNull(COMMAND_TIMEOUT) {
                        pi.prompt(directory, message)
                    } ?: Result.Failure(COMMAND_TIMED_OUT_ERROR)
                }.flatMap { it }
                val outcome = finalizePromptOutcome(result)
                finished = true
                reply.trySend(outcome)
            } finally {
                if (!finished) {
                    mutableState.update { current -> releaseActivity(current, ChatSessionActivity.Sending) }
                }
                reply.close()
            }
        }
        return reply.receiveCatching().getOrNull() ?: throw CancellationException("Chat session closed.")
    }

    suspend fun requestStopPrompt(promptId: String): Result<Unit, String> {
        val target = ChatSessionActivity.Cancelling(promptId)
        val previous = mutableState.getAndUpdate { current ->
            if (current is ChatSessionState.Ready && current.activity.isIdleOrError()) {
                current.copy(activity = target)
            } else {
                current
            }
        }
        stopRejectionReason(previous)?.let { return it }
        val directory = projectChatDirectory(project)
        val reply = Channel<Result<Unit, String>>(1)
        scope.launch {
            var finished = false
            try {
                val result = captureResult({ it.message ?: COMMAND_TIMED_OUT_ERROR }) {
                    withTimeoutOrNull(COMMAND_TIMEOUT) {
                        pi.cancelPrompt(directory, promptId)
                    } ?: Result.Failure(COMMAND_TIMED_OUT_ERROR)
                }.flatMap { it }
                val outcome = finalizeStopOutcome(promptId, result)
                finished = true
                reply.trySend(outcome)
            } finally {
                if (!finished) {
                    mutableState.update { current -> releaseActivity(current, target) }
                }
                reply.close()
            }
        }
        return reply.receiveCatching().getOrNull() ?: throw CancellationException("Chat session closed.")
    }

    private fun finalizeOpening(result: Result<PiSessionState, String>): Result<Unit, String> {
        val directory = projectChatDirectory(project)
        val latestSessions = pi.state.value
        val previous = mutableState.getAndUpdate { current ->
            if (current != ChatSessionState.Opening) current
            else when (result) {
                is Result.Success -> applyPiSessions(ChatSessionState.Loading, latestSessions, directory)
                is Result.Failure -> ChatSessionState.OpenFailed(result.error)
            }
        }
        return when (previous) {
            is ChatSessionState.Ready -> Result.Success(Unit)
            is ChatSessionState.Disconnected -> Result.Failure(previous.error)
            ChatSessionState.Opening -> when (result) {
                is Result.Success -> latestSessions.error?.let { Result.Failure(it) } ?: Result.Success(Unit)
                is Result.Failure -> Result.Failure(result.error)
            }
            ChatSessionState.Loading, is ChatSessionState.OpenFailed -> Result.Failure(CHAT_NOT_READY_ERROR)
        }
    }

    private fun finalizePromptOutcome(result: Result<String, String>): Result<String, String> {
        val previous = mutableState.getAndUpdate { current -> finalizePrompt(current, result) }
        return when {
            previous is ChatSessionState.Disconnected -> Result.Failure(previous.error)
            previous !is ChatSessionState.Ready -> Result.Failure(CHAT_NOT_READY_ERROR)
            previous.activity != ChatSessionActivity.Sending -> Result.Failure(CHAT_NOT_READY_ERROR)
            else -> result
        }
    }

    private fun finalizeStopOutcome(promptId: String, result: Result<Unit, String>): Result<Unit, String> {
        val previous = mutableState.getAndUpdate { current -> finalizeStop(current, promptId, result) }
        return when {
            previous is ChatSessionState.Disconnected -> Result.Failure(previous.error)
            previous !is ChatSessionState.Ready -> Result.Failure(CHAT_NOT_READY_ERROR)
            previous.activity != ChatSessionActivity.Cancelling(promptId) -> Result.Failure(CHAT_NOT_READY_ERROR)
            else -> result
        }
    }
}

private fun applyPiSessions(
    current: ChatSessionState,
    sessions: PiSessionsState,
    directory: String,
): ChatSessionState {
    val piSession = sessions.byDirectory[directory]
    val error = sessions.error
    return when {
        error != null -> ChatSessionState.Disconnected(error, piSession)
        piSession != null -> {
            val previousActivity = (current as? ChatSessionState.Ready)?.activity ?: ChatSessionActivity.Idle
            ChatSessionState.Ready(
                session = piSession,
                activity = reconcileActivity(previousActivity, piSession),
            )
        }
        current is ChatSessionState.Opening -> current
        current is ChatSessionState.OpenFailed -> current
        else -> ChatSessionState.Loading
    }
}

private fun reconcileActivity(
    activity: ChatSessionActivity,
    session: PiSessionState,
): ChatSessionActivity = when (activity) {
    ChatSessionActivity.Idle -> ChatSessionActivity.Idle
    ChatSessionActivity.Sending -> ChatSessionActivity.Sending
    is ChatSessionActivity.Cancelling -> activity
    is ChatSessionActivity.PendingPrompt -> when (session.prompt) {
        is PiPromptState.Running, is PiPromptState.Stopping, is PiPromptState.Finished -> ChatSessionActivity.Idle
        null -> activity
    }
    is ChatSessionActivity.SendError -> when (session.prompt) {
        is PiPromptState.Running, is PiPromptState.Stopping -> ChatSessionActivity.Idle
        is PiPromptState.Finished, null -> activity
    }
    is ChatSessionActivity.CancelError ->
        if (session.prompt == PiPromptState.Running(activity.promptId)) activity else ChatSessionActivity.Idle
}

private fun finalizePrompt(
    current: ChatSessionState,
    result: Result<String, String>,
): ChatSessionState {
    if (current !is ChatSessionState.Ready || current.activity != ChatSessionActivity.Sending) return current
    val nextActivity = when (result) {
        is Result.Success -> when (val prompt = current.session.prompt) {
            is PiPromptState.Running, is PiPromptState.Stopping -> ChatSessionActivity.Idle
            is PiPromptState.Finished ->
                if (prompt.id == result.value) ChatSessionActivity.Idle else ChatSessionActivity.PendingPrompt(result.value)
            null -> ChatSessionActivity.PendingPrompt(result.value)
        }
        is Result.Failure -> ChatSessionActivity.SendError(result.error)
    }
    return current.copy(activity = nextActivity)
}

private fun finalizeStop(
    current: ChatSessionState,
    promptId: String,
    result: Result<Unit, String>,
): ChatSessionState {
    if (current !is ChatSessionState.Ready || current.activity != ChatSessionActivity.Cancelling(promptId)) {
        return current
    }
    val nextActivity = when (result) {
        is Result.Success -> ChatSessionActivity.Idle
        is Result.Failure -> if (current.session.prompt == PiPromptState.Running(promptId)) {
            ChatSessionActivity.CancelError(promptId, result.error)
        } else {
            ChatSessionActivity.Idle
        }
    }
    return current.copy(activity = nextActivity)
}

private fun releaseActivity(
    current: ChatSessionState,
    expected: ChatSessionActivity,
): ChatSessionState = if (current is ChatSessionState.Ready && current.activity == expected) {
    current.copy(activity = ChatSessionActivity.Idle)
} else {
    current
}

private fun ChatSessionState.Ready.canAcceptPrompt(): Boolean =
    !session.busy && activity.isIdleOrError()

private fun ChatSessionActivity.isIdleOrError(): Boolean = when (this) {
    ChatSessionActivity.Idle,
    is ChatSessionActivity.SendError,
    is ChatSessionActivity.CancelError -> true
    ChatSessionActivity.Sending,
    is ChatSessionActivity.PendingPrompt,
    is ChatSessionActivity.Cancelling -> false
}

private fun rejectionReason(previous: ChatSessionState): Result.Failure<String>? = when (previous) {
    is ChatSessionState.Disconnected -> Result.Failure(previous.error)
    is ChatSessionState.Ready ->
        if (previous.canAcceptPrompt()) null else Result.Failure(COMMAND_IN_PROGRESS_ERROR)
    ChatSessionState.Loading, ChatSessionState.Opening, is ChatSessionState.OpenFailed ->
        Result.Failure(CHAT_NOT_READY_ERROR)
}

private fun stopRejectionReason(previous: ChatSessionState): Result.Failure<String>? = when (previous) {
    is ChatSessionState.Disconnected -> Result.Failure(previous.error)
    is ChatSessionState.Ready ->
        if (previous.activity.isIdleOrError()) null else Result.Failure(COMMAND_IN_PROGRESS_ERROR)
    ChatSessionState.Loading, ChatSessionState.Opening, is ChatSessionState.OpenFailed ->
        Result.Failure(CHAT_NOT_READY_ERROR)
}
