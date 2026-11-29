package com.zoffl.mybot.app.stateful

import com.zoffl.mybot.app.gateway.PiEvent
import com.zoffl.mybot.app.gateway.PiGateway
import com.zoffl.mybot.app.gateway.PiPromptState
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
    val byDirectory: Map<String, PiSessionState> = emptyMap(),
    val error: String? = null,
)

class PiSessions(
    private val pi: PiGateway,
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

    suspend fun openSession(cwd: String): Result<PiSessionState, String> {
        val session = pi.openSession(cwd).getOrElse { return Result.Failure(it) }
        stateful.update {
            if (cwd in byDirectory) {
                this
            } else {
                val initial = if (error == null) session else session.withoutActivePrompt()
                copy(byDirectory = byDirectory + (cwd to initial))
            }
        }
        return Result.Success(session)
    }

    suspend fun prompt(cwd: String, message: String): Result<String, String> =
        pi.prompt(cwd, message)

    suspend fun cancelPrompt(cwd: String, promptId: String): Result<Unit, String> =
        pi.cancelPrompt(cwd, promptId)

    private suspend fun collectEvents() {
        while (true) {
            when (val event = pi.nextEvent()) {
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
                copy(byDirectory = byDirectory + (event.cwd to event.session))
            }
            is PiEvent.MessageUpdated -> stateful.update {
                val session = byDirectory[event.cwd]
                if (session == null || event.sessionId != session.sessionId || !session.busy) {
                    this
                } else {
                    copy(byDirectory = byDirectory + (event.cwd to session.copy(partial = event.message)))
                }
            }
        }
    }

    private fun failConnection(message: String) {
        stateful.update {
            copy(
                error = message,
                byDirectory = byDirectory.mapValues { (_, session) ->
                    session.withoutActivePrompt()
                },
            )
        }
    }
}

private fun PiSessionState.withoutActivePrompt(): PiSessionState =
    copy(busy = false, prompt = prompt as? PiPromptState.Finished)
