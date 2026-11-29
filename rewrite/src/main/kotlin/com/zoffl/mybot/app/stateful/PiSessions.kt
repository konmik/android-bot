package com.zoffl.mybot.app.stateful

import com.zoffl.mybot.app.gateway.PiEvent
import com.zoffl.mybot.app.gateway.PiGateway
import com.zoffl.mybot.app.gateway.PiPromptState
import com.zoffl.mybot.app.gateway.PiSessionState
import com.zoffl.mybot.app.util.AppDispatchers
import com.zoffl.mybot.app.util.Result
import com.zoffl.mybot.app.util.getOrElse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class PiSessionsState(
    val byDirectory: Map<String, PiSessionState> = emptyMap(),
    val error: String? = null,
)

class PiSessions(
    private val pi: PiGateway,
    dispatchers: AppDispatchers,
) {
    private val mutableState = MutableStateFlow(PiSessionsState())
    val state: StateFlow<PiSessionsState> = mutableState.asStateFlow()

    init {
        CoroutineScope(dispatchers.io).launch { collectEvents() }
    }

    suspend fun openSession(cwd: String): Result<PiSessionState, String> {
        val session = pi.openSession(cwd).getOrElse { return Result.Failure(it) }
        mutableState.update { current ->
            if (cwd in current.byDirectory) current
            else {
                val initial = if (current.error == null) session else session.withoutActivePrompt()
                current.copy(byDirectory = current.byDirectory + (cwd to initial))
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
            is PiEvent.SessionUpdated -> mutableState.update {
                it.copy(byDirectory = it.byDirectory + (event.cwd to event.session))
            }
            is PiEvent.MessageUpdated -> mutableState.update { current ->
                val session = current.byDirectory[event.cwd] ?: return@update current
                if (event.sessionId != session.sessionId || !session.busy) return@update current
                current.copy(byDirectory = current.byDirectory + (event.cwd to session.copy(partial = event.message)))
            }
        }
    }

    private fun failConnection(error: String) {
        mutableState.update { current ->
            current.copy(
                error = error,
                byDirectory = current.byDirectory.mapValues { (_, session) ->
                    session.withoutActivePrompt()
                },
            )
        }
    }
}

private fun PiSessionState.withoutActivePrompt(): PiSessionState =
    copy(busy = false, prompt = prompt as? PiPromptState.Finished)
