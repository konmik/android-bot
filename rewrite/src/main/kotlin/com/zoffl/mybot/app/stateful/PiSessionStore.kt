package com.zoffl.mybot.app.stateful

import com.zoffl.mybot.app.gateway.pi.PiGateway
import com.zoffl.mybot.app.gateway.pi.PiSessionState
import com.zoffl.mybot.app.util.AppDispatchers
import com.zoffl.mybot.app.util.Result
import com.zoffl.mybot.app.util.Stateful
import com.zoffl.mybot.app.util.stateful
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow

data class PiSessionsState(
    val sessionsByDirectory: Map<String, PiSessionState> = emptyMap(),
    val connectionError: String? = null,
)

class PiSessionStore(
    private val gateway: PiGateway,
    dispatchers: AppDispatchers,
) {
    private val scope = CoroutineScope(dispatchers.io)
    private val stateful: Stateful<PiSessionsState> = stateful(
        scope = scope,
        initial = PiSessionsState(),
        reduce = { snapshot ->
            PiSessionsState(
                sessionsByDirectory = snapshot.sessionsByDirectory,
                connectionError = snapshot.connectionError,
            )
        },
        combined = gateway.updates,
    )
    val state: StateFlow<PiSessionsState> = stateful.state

    suspend fun openSession(workingDirectory: String): Result<PiSessionState, String> =
        gateway.openSession(workingDirectory)

    suspend fun startPrompt(workingDirectory: String, message: String): Result<String, String> =
        gateway.startPrompt(workingDirectory, message)

    suspend fun cancelPrompt(workingDirectory: String, promptId: String): Result<Unit, String> =
        gateway.cancelPrompt(workingDirectory, promptId)
}
