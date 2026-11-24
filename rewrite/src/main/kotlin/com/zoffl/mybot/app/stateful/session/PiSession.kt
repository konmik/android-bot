package com.zoffl.mybot.app.stateful.session

import com.zoffl.mybot.app.gateway.PiGateway
import com.zoffl.mybot.app.gateway.PiHost
import com.zoffl.mybot.app.gateway.PiHostState
import com.zoffl.mybot.app.gateway.PiSessionState
import com.zoffl.mybot.app.util.AppDispatchers
import com.zoffl.mybot.app.util.Result
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

sealed interface SessionState {
    data object Loading : SessionState
    data class Ready(val session: PiSessionState) : SessionState
    data class Unavailable(val error: String) : SessionState
}

class PiSession(pi: PiGateway, host: PiHost, dispatchers: AppDispatchers, cwd: String) {
    private val scope = CoroutineScope(dispatchers.io)
    private val queryState = MutableStateFlow<SessionState>(SessionState.Loading)
    val state: StateFlow<SessionState> = combine(host.state, queryState, ::sessionState).stateIn(
        scope,
        SharingStarted.Eagerly,
        sessionState(host.state.value, queryState.value),
    )

    init {
        scope.launch {
            val loaded = when (val session = pi.getSessionState(cwd)) {
                is Result.Success -> SessionState.Ready(session.value)
                is Result.Failure -> SessionState.Unavailable(session.error)
            }
            queryState.update { loaded }
        }
    }
}

private fun sessionState(hostState: PiHostState, queryState: SessionState): SessionState =
    if (hostState is PiHostState.Unavailable) SessionState.Unavailable(hostState.error) else queryState
