package com.zoffl.mybot.ui.chat

import androidx.lifecycle.SavedStateHandle
import com.zoffl.mybot.stateful.chat.ChatProjects
import com.zoffl.mybot.stateful.device.DeviceState
import com.zoffl.mybot.readiness.SetupReady
import com.zoffl.mybot.readiness.setupReadiness
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.handleFailure
import com.zoffl.mybot.result.map
import com.zoffl.mybot.stateful.search.SearchState
import com.zoffl.mybot.stateful.settings.CredentialStatus
import com.zoffl.mybot.stateful.settings.ProviderState
import com.zoffl.mybot.utils.restartableLoadOperation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class ChatRoute(
    private val providers: StateFlow<ProviderState>,
    private val device: StateFlow<DeviceState>,
    private val credentials: StateFlow<CredentialStatus>,
    private val search: StateFlow<SearchState>,
    private val projectId: String?,
    private val sessions: ChatProjects,
    private val loadSearch: suspend () -> Result<Unit, String>,
    private val savedState: SavedStateHandle,
    private val scope: CoroutineScope,
    private val routeId: String,
) {
    private val mutableState = MutableStateFlow(ChatRouteState(routeId = routeId))
    val state = mutableState.asStateFlow()
    private var entered = false
    private var clearing = false
    private val loadSelection = scope.restartableLoadOperation<String?, String>(
        load = load@{
            if (state.value.setupRequired) Result.Success(null)
            else {
                loadSearch().handleFailure { return@load Result.Failure(it) }
                setupReadiness(providers, device, credentials, search).first { it is SetupReady }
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
            setupReadiness(providers, device, credentials, search).collect { readiness ->
                if (readiness is SetupReady) entered = true
                else if (entered) {
                    mutableState.update { it.copy(setupRequired = true, loading = false) }
                    loadSelection()
                }
            }
        }
    }

    fun resume() {
        if (state.value.setupRequired || clearing) return
        mutableState.update { it.copy(loading = true, error = null) }
        loadSelection()
    }

    fun clear() {
        if (state.value.loading || state.value.setupRequired || clearing) return
        clearing = true
        mutableState.update { it.copy(loading = true, error = null) }
        scope.launch {
            try {
                sessions.clear().handleFailure { mutableState.update { state -> state.copy(loading = false, error = it) }; return@launch }
                savedState["session-id"] = sessions.state.value.chat.sessionId
                mutableState.update { it.copy(sessionId = sessions.state.value.chat.sessionId, loading = false) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                mutableState.update { it.copy(loading = false, error = error.message ?: "Could not clear the chat.") }
            } finally { clearing = false }
        }
    }
}

