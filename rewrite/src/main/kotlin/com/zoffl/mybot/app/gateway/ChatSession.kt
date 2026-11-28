package com.zoffl.mybot.app.gateway

import com.zoffl.mybot.app.BuildConfig
import com.zoffl.mybot.app.util.AppDispatchers
import com.zoffl.mybot.app.util.Result
import com.zoffl.mybot.app.util.captureResult
import com.zoffl.mybot.app.util.flatMap
import com.zoffl.mybot.app.util.getOrElse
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
    private val directory = projectChatDirectory(project)
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val mutableState = MutableStateFlow<ChatSessionState>(
        reconcileWithPi(ChatSessionState.Loading, pi.state.value, directory),
    )
    val state = mutableState.asStateFlow()

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            pi.state.collect { sessions ->
                mutableState.update { current -> reconcileWithPi(current, sessions, directory) }
            }
        }
        scope.launch { open() }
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
        return runInSessionScope(
            timeoutError = OPEN_TIMED_OUT_ERROR,
            onAbort = { current -> if (current == ChatSessionState.Opening) ChatSessionState.Loading else current },
            execute = {
                storage.openChatDirectory(project).flatMap { openedDirectory ->
                    pi.openSession(openedDirectory)
                }
            },
            finalize = ::finalizeOpening,
        )
    }

    suspend fun submitPrompt(message: String): Result<String, String> {
        if (message.isBlank()) {
            return tryStartActivity(ChatSessionActivity.SendError(BLANK_MESSAGE_ERROR), ChatSessionState.Ready::canSendPrompt)
                .flatMap { Result.Failure(BLANK_MESSAGE_ERROR) }
        }
        tryStartActivity(ChatSessionActivity.Sending, ChatSessionState.Ready::canSendPrompt)
            .getOrElse { return Result.Failure(it) }
        return runInSessionScope(
            timeoutError = COMMAND_TIMED_OUT_ERROR,
            onAbort = { current -> clearActivityIf(current, ChatSessionActivity.Sending) },
            execute = { pi.prompt(directory, message) },
            finalize = { result ->
                val next = when (result) {
                    is Result.Success -> ChatSessionActivity.PendingPrompt(result.value)
                    is Result.Failure -> ChatSessionActivity.SendError(result.error)
                }
                finishActivity(ChatSessionActivity.Sending, next, result)
            },
        )
    }

    suspend fun requestStopPrompt(promptId: String): Result<Unit, String> {
        val cancelling = ChatSessionActivity.Cancelling(promptId)
        tryStartActivity(cancelling) { it.activity.canStartCommand() }
            .getOrElse { return Result.Failure(it) }
        return runInSessionScope(
            timeoutError = COMMAND_TIMED_OUT_ERROR,
            onAbort = { current -> clearActivityIf(current, cancelling) },
            execute = { pi.cancelPrompt(directory, promptId) },
            finalize = { result ->
                val next = when (result) {
                    is Result.Success -> ChatSessionActivity.Idle
                    is Result.Failure -> ChatSessionActivity.CancelError(promptId, result.error)
                }
                finishActivity(cancelling, next, result)
            },
        )
    }

    private suspend fun <T, R> runInSessionScope(
        timeoutError: String,
        onAbort: (ChatSessionState) -> ChatSessionState,
        execute: suspend () -> Result<T, String>,
        finalize: (Result<T, String>) -> Result<R, String>,
    ): Result<R, String> {
        val reply = Channel<Result<R, String>>(1)
        scope.launch {
            var finished = false
            try {
                val result = captureResult({ it.message ?: timeoutError }) {
                    withTimeoutOrNull(COMMAND_TIMEOUT) { execute() } ?: Result.Failure(timeoutError)
                }.flatMap { it }
                val outcome = finalize(result)
                finished = true
                reply.trySend(outcome)
            } finally {
                if (!finished) {
                    mutableState.update(onAbort)
                }
                reply.close()
            }
        }
        return reply.receiveCatching().getOrNull() ?: throw CancellationException("Chat session closed.")
    }

    private fun tryStartActivity(
        next: ChatSessionActivity,
        canStart: (ChatSessionState.Ready) -> Boolean,
    ): Result<Unit, String> {
        val previous = mutableState.getAndUpdate { current ->
            if (current is ChatSessionState.Ready && canStart(current)) {
                current.copy(activity = next)
            } else {
                current
            }
        }
        return when (previous) {
            is ChatSessionState.Disconnected -> Result.Failure(previous.error)
            is ChatSessionState.Ready ->
                if (canStart(previous)) Result.Success(Unit) else Result.Failure(COMMAND_IN_PROGRESS_ERROR)
            ChatSessionState.Loading, ChatSessionState.Opening, is ChatSessionState.OpenFailed ->
                Result.Failure(CHAT_NOT_READY_ERROR)
        }
    }

    private fun finalizeOpening(result: Result<PiSessionState, String>): Result<Unit, String> {
        val latestSessions = pi.state.value
        val previous = mutableState.getAndUpdate { current ->
            if (current != ChatSessionState.Opening) current
            else when (result) {
                is Result.Success -> reconcileWithPi(ChatSessionState.Loading, latestSessions, directory)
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

    private fun <T> finishActivity(
        expected: ChatSessionActivity,
        next: ChatSessionActivity,
        result: Result<T, String>,
    ): Result<T, String> {
        val previous = mutableState.getAndUpdate { current ->
            if (current is ChatSessionState.Ready && current.activity == expected) {
                current.copy(activity = reconcileActivity(next, current.session))
            } else {
                current
            }
        }
        return when {
            previous is ChatSessionState.Disconnected -> Result.Failure(previous.error)
            previous is ChatSessionState.Ready && previous.activity == expected -> result
            else -> Result.Failure(CHAT_NOT_READY_ERROR)
        }
    }
}

fun ChatSessionState.Ready.canSendPrompt(): Boolean =
    !session.busy && activity.canStartCommand()

fun ChatSessionState.Ready.canStopPrompt(): Boolean =
    session.prompt is PiPromptState.Running && activity.canStartCommand()

private fun ChatSessionActivity.canStartCommand(): Boolean = when (this) {
    ChatSessionActivity.Idle,
    is ChatSessionActivity.SendError,
    is ChatSessionActivity.CancelError -> true
    ChatSessionActivity.Sending,
    is ChatSessionActivity.PendingPrompt,
    is ChatSessionActivity.Cancelling -> false
}

private fun reconcileWithPi(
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
        current is ChatSessionState.Opening || current is ChatSessionState.OpenFailed -> current
        else -> ChatSessionState.Loading
    }
}

private fun reconcileActivity(
    activity: ChatSessionActivity,
    session: PiSessionState,
): ChatSessionActivity = when (activity) {
    ChatSessionActivity.Idle,
    ChatSessionActivity.Sending,
    is ChatSessionActivity.Cancelling -> activity
    is ChatSessionActivity.PendingPrompt -> when (val prompt = session.prompt) {
        is PiPromptState.Running, is PiPromptState.Stopping -> ChatSessionActivity.Idle
        is PiPromptState.Finished -> if (prompt.id == activity.promptId) ChatSessionActivity.Idle else activity
        null -> activity
    }
    is ChatSessionActivity.SendError -> when (session.prompt) {
        is PiPromptState.Running, is PiPromptState.Stopping -> ChatSessionActivity.Idle
        is PiPromptState.Finished, null -> activity
    }
    is ChatSessionActivity.CancelError ->
        if (session.prompt == PiPromptState.Running(activity.promptId)) activity else ChatSessionActivity.Idle
}

private fun clearActivityIf(
    current: ChatSessionState,
    expected: ChatSessionActivity,
): ChatSessionState = if (current is ChatSessionState.Ready && current.activity == expected) {
    current.copy(activity = ChatSessionActivity.Idle)
} else {
    current
}
