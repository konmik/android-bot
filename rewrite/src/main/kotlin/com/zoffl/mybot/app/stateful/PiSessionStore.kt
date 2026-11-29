package com.zoffl.mybot.app.stateful

import com.zoffl.mybot.app.gateway.PiEvent
import com.zoffl.mybot.app.gateway.PiPromptState
import com.zoffl.mybot.app.gateway.PiRpcClient
import com.zoffl.mybot.app.gateway.PiSessionState
import com.zoffl.mybot.app.util.AppDispatchers
import com.zoffl.mybot.app.util.Result
import com.zoffl.mybot.app.util.Stateful
import com.zoffl.mybot.app.util.getOrElse
import com.zoffl.mybot.app.util.stateful
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch

data class PiSessionsState(
    val sessionsByDirectory: Map<String, PiSessionState> = emptyMap(),
    val connectionError: String? = null,
)

class PiSessionStore(
    private val rpcClient: PiRpcClient,
    dispatchers: AppDispatchers,
) {
    private val scope = CoroutineScope(dispatchers.io)
    private val stateful: Stateful<PiSessionsState> = stateful(
        scope = scope,
        initial = PiSessionsState(),
        reduce = { this },
        combined = emptyFlow<Unit>(),
    )
    val state: StateFlow<PiSessionsState> = stateful.state

    init {
        scope.launch { collectEvents() }
    }

    suspend fun openSession(workingDirectory: String): Result<PiSessionState, String> {
        val session = rpcClient.openSession(workingDirectory).getOrElse { return Result.Failure(it) }
        stateful.update {
            if (workingDirectory in sessionsByDirectory) {
                this
            } else {
                val initial = if (connectionError == null) session else session.withoutActivePrompt()
                copy(sessionsByDirectory = sessionsByDirectory + (workingDirectory to initial))
            }
        }
        return Result.Success(session)
    }

    suspend fun startPrompt(workingDirectory: String, message: String): Result<String, String> =
        rpcClient.startPrompt(workingDirectory, message)

    suspend fun cancelPrompt(workingDirectory: String, promptId: String): Result<Unit, String> =
        rpcClient.cancelPrompt(workingDirectory, promptId)

    private suspend fun collectEvents() {
        while (true) {
            when (val event = rpcClient.receiveEvent()) {
                is Result.Success -> applyEvent(event.value)
                is Result.Failure -> {
                    failConnection(event.error)
                    return
                }
            }
        }
    }

    private fun applyEvent(event: PiEvent) {
        when (event) {
            is PiEvent.SessionUpdated -> stateful.update {
                copy(sessionsByDirectory = sessionsByDirectory + (event.workingDirectory to event.session))
            }
            is PiEvent.StreamingMessageUpdated -> stateful.update {
                val session = sessionsByDirectory[event.workingDirectory]
                if (session == null || event.sessionId != session.sessionId || !session.isBusy) {
                    this
                } else {
                    copy(
                        sessionsByDirectory = sessionsByDirectory + (
                            event.workingDirectory to session.copy(streamingMessage = event.message)
                        ),
                    )
                }
            }
        }
    }

    private fun failConnection(message: String) {
        stateful.update {
            copy(
                connectionError = message,
                sessionsByDirectory = sessionsByDirectory.mapValues { (_, session) ->
                    session.withoutActivePrompt()
                },
            )
        }
    }
}

private fun PiSessionState.withoutActivePrompt(): PiSessionState =
    copy(isBusy = false, prompt = prompt as? PiPromptState.Finished)
