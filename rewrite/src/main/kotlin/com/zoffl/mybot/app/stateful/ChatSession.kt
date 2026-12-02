@file:OptIn(ExperimentalForInheritanceCoroutinesApi::class)

package com.zoffl.mybot.app.stateful

import com.zoffl.mybot.app.BuildConfig
import com.zoffl.mybot.app.gateway.PROOT_PROJECTS_PATH
import com.zoffl.mybot.app.gateway.pi.PiGateway
import com.zoffl.mybot.app.gateway.pi.PiPromptState
import com.zoffl.mybot.app.gateway.pi.PiSessionEvent
import com.zoffl.mybot.app.gateway.pi.PiSessionState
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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

private val COMMAND_TIMEOUT = BuildConfig.PI_RPC_TIMEOUT_SECONDS.seconds
private val IDLE_TIMEOUT = BuildConfig.CHAT_SESSION_IDLE_TIMEOUT_SECONDS.seconds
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
    ) : ChatSessionState
    data class Disconnected(
        val error: String,
        val session: PiSessionState? = null,
    ) : ChatSessionState
}

private class CollectorTracker {
    val collectors = MutableStateFlow(0)
    val touched = MutableStateFlow(0L)

    fun touch() {
        touched.update { it + 1 }
    }

    fun updateCollectors(delta: Int) {
        collectors.update { it + delta }
    }
}

private class SessionEntry(
    val session: ChatSession,
    val scope: CoroutineScope,
    val tracker: CollectorTracker,
)

class ChatSessionRepository(
    private val gateway: PiGateway,
    private val dispatchers: AppDispatchers,
) {
    private val sessions = ConcurrentHashMap<String, SessionEntry>()

    fun getOrCreate(project: String): ChatSession {
        var created: SessionEntry? = null
        val entry = sessions.compute(project) { _, existing ->
            if (existing != null) {
                created = null
                existing.tracker.touch()
                existing
            } else {
                val sessionScope = CoroutineScope(dispatchers.io + SupervisorJob())
                val tracker = CollectorTracker()
                val next = SessionEntry(
                    session = ChatSession(project, gateway, sessionScope, tracker::updateCollectors),
                    scope = sessionScope,
                    tracker = tracker,
                )
                created = next
                next
            }
        }!!
        created?.let { monitorIdleShutdown(project, it) }
        return entry.session
    }

    private fun monitorIdleShutdown(project: String, entry: SessionEntry) {
        entry.scope.launch {
            combine(entry.tracker.collectors, entry.tracker.touched) { count, touch -> count to touch }
                .collectLatest { (count, touch) ->
                    if (count == 0) {
                        delay(IDLE_TIMEOUT)
                        sessions.compute(project) { _, existing ->
                            if (existing === entry &&
                                existing.tracker.collectors.value == 0 &&
                                existing.tracker.touched.value == touch
                            ) {
                                entry.scope.cancel()
                                null
                            } else {
                                existing
                            }
                        }
                    }
                }
        }
    }
}

class ChatSession(
    private val project: String,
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

    suspend fun submitPrompt(message: String): Result<String, String> {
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

    suspend fun stopPrompt(promptId: String): Result<Unit, String> = runCommand(
        fallbackError = STOP_FAILED_ERROR,
        action = { gateway.cancelPrompt(workingDirectory, promptId) },
    ) { result, _ ->
        stateful.update {
            if (this is ChatSessionState.Ready && session.prompt == PiPromptState.Running(promptId)) {
                when (result) {
                    is Result.Success -> copy(commandError = null)
                    is Result.Failure -> copy(commandError = result.error)
                }
            } else {
                this
            }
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
    )
    is PiSessionEvent.OpenFailed -> ChatSessionState.OpenFailed(event.error)
    is PiSessionEvent.Disconnected -> ChatSessionState.Disconnected(event.error, event.session)
}

private fun retainCommandError(previous: ChatSessionState.Ready, next: PiSessionState): String? =
    previous.commandError?.takeIf {
        next.sessionId == previous.session.sessionId && next.prompt == previous.session.prompt
    }
