package com.zoffl.mybot.ui.chat

import com.zoffl.mybot.stateful.readiness.SetupReadiness
import kotlinx.coroutines.flow.StateFlow
import androidx.lifecycle.SavedStateHandle
import com.zoffl.mybot.stateful.chat.ChatProjects
import com.zoffl.mybot.stateful.readiness.SetupReady
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.map
import com.zoffl.mybot.utils.restartableLoadOperation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

interface ChatRoute {
    val state: StateFlow<ChatRouteState>
    fun resume()
}

class DefaultChatRoute(
    private val readiness: SetupReadiness,
    private val projectId: String?,
    private val sessions: ChatProjects,
    private val loadSearch: suspend () -> Result<Unit, String>,
    private val savedState: SavedStateHandle,
    private val scope: CoroutineScope,
    private val routeId: String,
) : ChatRoute {
    private val mutableState = MutableStateFlow(ChatRouteState(routeId = routeId))
    override val state = mutableState.asStateFlow()
    private var entered = false
    private val loadSelection = scope.restartableLoadOperation<String?, String>(
        load = load@{
            if (state.value.setupRequired) Result.Success(null)
            else {
                loadSearch().handleFailure { return@load Result.Failure(it) }
                readiness.awaitReady()
                sessions.select(projectId).map { sessions.state.value.chat.sessionId }
            }
        },
        exceptionToFailure = { it.message ?: "Could not open the project." },
        onResult = { result ->
            if (!state.value.setupRequired) when (result) {
                is Result.Success -> {
                    savedState["session-id"] = result.value
                    mutableState.value = ChatRouteState(result.value, loading = false, routeId = routeId)
                }
                is Result.Failure -> mutableState.value = ChatRouteState(loading = false, error = result.error, routeId = routeId)
            }
        },
    )

    init {
        scope.launch {
            readiness.state.collect { readiness ->
                if (readiness is SetupReady) entered = true
                else if (entered) {
                    mutableState.update { it.copy(setupRequired = true, loading = false) }
                    loadSelection()
                }
            }
        }
    }

    override fun resume() {
        if (state.value.setupRequired) return
        mutableState.update { it.copy(loading = true, error = null) }
        loadSelection()
    }

}

