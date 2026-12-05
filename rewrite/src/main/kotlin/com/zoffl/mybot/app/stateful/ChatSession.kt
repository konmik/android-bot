@file:OptIn(ExperimentalForInheritanceCoroutinesApi::class)

package com.zoffl.mybot.app.stateful

import com.zoffl.mybot.app.BuildConfig
import com.zoffl.mybot.app.gateway.PROOT_PROJECTS_PATH
import com.zoffl.mybot.app.gateway.pi.PiGateway
import com.zoffl.mybot.app.gateway.pi.PiPromptState
import com.zoffl.mybot.app.gateway.pi.PiSessionEvent
import com.zoffl.mybot.app.gateway.pi.PiSessionState
import com.zoffl.mybot.app.util.Result
import com.zoffl.mybot.app.util.Stateful
import com.zoffl.mybot.app.util.captureResult
import com.zoffl.mybot.app.util.flatMap
import com.zoffl.mybot.app.util.stateful
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

private val COMMAND_TIMEOUT = BuildConfig.PI_RPC_TIMEOUT_SECONDS.seconds
private const val BLANK_MESSAGE_ERROR = "Enter a message."
private const val SEND_FAILED_ERROR = "Could not send the message."
private const val STOP_FAILED_ERROR = "Could not stop the response."
private const val COMMAND_TIMED_OUT_ERROR = "Pi did not reply in time."

sealed interface ChatSessionState {
    data object Loading : ChatSessionState
    data class OpenFailed(val error: String) : ChatSessionState
    data class Ready(
        val session: PiSessionState,
        val commandError: String? = null,
        val completedPrompts: Int = 0,
    ) : ChatSessionState
    data class Disconnected(
        val error: String,
        val session: PiSessionState? = null,
    ) : ChatSessionState
}

class ChatSession(
    project: String,
    private val gateway: PiGateway,
    private val scope: CoroutineScope,
    onCollectorDelta: (Int) -> Unit = {},
) {
    private val workingDirectory = projectWorkingDirectory(project)
    private val stateful: Stateful<ChatSessionState> = stateful(
        scope = scope,
        initial = ChatSessionState.Loading,
        reduce = { event -> deriveChatSessionState(this, event) },
        combined = gateway.observeSession(workingDirectory),
    )
    val state: StateFlow<ChatSessionState> = countingStateFlow(stateful.state, onCollectorDelta)

    suspend fun submitPrompt(message: String): Result<Unit, String> {
        if (message.isBlank()) {
            stateful.update {
                if (this is ChatSessionState.Ready) copy(commandError = BLANK_MESSAGE_ERROR) else this
            }
            return Result.Failure(BLANK_MESSAGE_ERROR)
        }
        return runCommand(
            fallbackError = SEND_FAILED_ERROR,
            action = { gateway.startPrompt(workingDirectory, message) },
        ) { result, sessionBeforePrompt ->
            stateful.update {
                when (this) {
                    is ChatSessionState.Ready -> when (result) {
                        is Result.Success -> copy(commandError = null)
                        is Result.Failure -> if (session.isBusy) this else copy(commandError = result.error)
                    }
                    else -> this
                }
            }
            if (result is Result.Success) {
                keepAliveWhileBusy(sessionBeforePrompt)
            }
        }
    }

    suspend fun stopPrompt(): Result<Unit, String> {
        val completedBefore = (state.value as? ChatSessionState.Ready)?.completedPrompts
        return runCommand(
            fallbackError = STOP_FAILED_ERROR,
            action = { gateway.cancelPrompt(workingDirectory) },
        ) { result, _ ->
            stateful.update { applyStopResult(this, completedBefore, result) }
        }
    }

    private suspend fun <T> runCommand(
        fallbackError: String,
        action: suspend () -> Result<T, String>,
        onComplete: (Result<T, String>, PiSessionState?) -> Unit,
    ): Result<T, String> {
        var outcome: Result<T, String>? = null
        scope.launch {
            val keepSubscribed = launch(start = CoroutineStart.UNDISPATCHED) { state.collect {} }
            try {
                val sessionBefore = (state.value as? ChatSessionState.Ready)?.session
                val result = captureResult({ it.message ?: fallbackError }) {
                    withTimeoutOrNull(COMMAND_TIMEOUT) { action() } ?: Result.Failure(COMMAND_TIMED_OUT_ERROR)
                }.flatMap { it }
                onComplete(result, sessionBefore)
                outcome = result
            } finally {
                keepSubscribed.cancel()
            }
        }.join()
        return outcome ?: throw CancellationException("Chat session closed.")
    }

    private fun keepAliveWhileBusy(sessionBeforePrompt: PiSessionState?) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            state.first { current ->
                current is ChatSessionState.Disconnected ||
                    current is ChatSessionState.OpenFailed ||
                    (current is ChatSessionState.Ready && !current.session.isBusy && current.session != sessionBeforePrompt)
            }
        }
    }
}

private fun <T> countingStateFlow(
    delegate: StateFlow<T>,
    onCollectorDelta: (Int) -> Unit,
): StateFlow<T> = object : StateFlow<T> by delegate {
    override suspend fun collect(collector: FlowCollector<T>): Nothing {
        onCollectorDelta(1)
        try {
            delegate.collect(collector)
        } finally {
            onCollectorDelta(-1)
        }
    }
}

private fun projectWorkingDirectory(project: String): String = "$PROOT_PROJECTS_PATH/$project"

private fun deriveChatSessionState(
    current: ChatSessionState,
    event: PiSessionEvent,
): ChatSessionState = when (event) {
    is PiSessionEvent.Ready -> ChatSessionState.Ready(
        session = event.session,
        commandError = (current as? ChatSessionState.Ready)?.let { retainCommandError(it, event.session) },
        completedPrompts = nextCompletedPrompts(current as? ChatSessionState.Ready, event.session),
    )
    is PiSessionEvent.OpenFailed -> ChatSessionState.OpenFailed(event.error)
    is PiSessionEvent.Disconnected -> ChatSessionState.Disconnected(event.error, event.session)
}

private fun retainCommandError(previous: ChatSessionState.Ready, next: PiSessionState): String? =
    previous.commandError?.takeIf { next.prompt == previous.session.prompt }

private fun applyStopResult(
    current: ChatSessionState,
    completedBefore: Int?,
    result: Result<Unit, String>,
): ChatSessionState {
    if (current !is ChatSessionState.Ready || !current.isSameRunningPrompt(completedBefore)) return current
    val error = if (result is Result.Failure) result.error else null
    return current.copy(commandError = error)
}

private fun ChatSessionState.Ready.isSameRunningPrompt(completedBefore: Int?): Boolean =
    session.prompt == PiPromptState.Running && completedPrompts == completedBefore

private fun nextCompletedPrompts(previous: ChatSessionState.Ready?, next: PiSessionState): Int {
    val count = previous?.completedPrompts ?: 0
    return if (isNewCompletion(previous?.session?.prompt, next.prompt)) count + 1 else count
}

private fun isNewCompletion(previous: PiPromptState?, next: PiPromptState?): Boolean =
    next is PiPromptState.Finished && next != previous
