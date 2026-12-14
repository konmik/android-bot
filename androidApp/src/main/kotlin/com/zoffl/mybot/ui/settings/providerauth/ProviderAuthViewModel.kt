package com.zoffl.mybot.ui.settings.providerauth

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.gateway.settings.AndroidProviderInteraction
import com.zoffl.mybot.gateway.settings.ProviderAuthState
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.settings.ProviderAuthentication
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.ProviderState
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.handleFailure
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class ProviderAuthUiState(
    val providerName: String = "",
    val auth: ProviderAuthState = ProviderAuthState(),
    val finished: Boolean = false,
    val error: String? = null,
)

private data class ProviderAuthFlowState(
    val active: Boolean = false,
    val loaded: Boolean = false,
    val finished: Boolean = false,
    val error: String? = null,
)

private fun providerAuthUiState(
    providerId: String,
    source: ProviderState,
    auth: ProviderAuthState,
    flow: ProviderAuthFlowState,
): ProviderAuthUiState {
    val catalog = when (source) {
        is Readiness.Ready -> source.state.catalog
        is Readiness.Partial -> source.state.catalog
        Readiness.Loading, Readiness.NotSetUp -> null
    }
    val name = catalog?.providers?.firstOrNull { it.id == providerId }?.name
        ?: if (flow.loaded) providerId else ""
    val visibleAuth = if (flow.active) auth else ProviderAuthState()
    return ProviderAuthUiState(
        providerName = name,
        auth = visibleAuth,
        finished = flow.finished,
        error = visibleAuth.error ?: flow.error,
    )
}

class ProviderAuthViewModel(
    private val session: ProviderModelsClient,
    private val authentication: ProviderAuthentication,
    private val interaction: AndroidProviderInteraction,
    private val savedState: SavedStateHandle,
) : ViewModel() {
    private val providerId = savedState.get<String>("provider")!!
    private val method = savedState.get<String>("method")!!
    private val draftId = savedState.get<String>("draft-id")
    private val local = MutableStateFlow(
        ProviderAuthFlowState(
            finished = savedState.get<Boolean>("finished") == true,
            error = if (savedState.get<Boolean>("started") == true && savedState.get<Boolean>("finished") != true) {
                "Sign-in was interrupted. Go back and try again."
            } else null,
        ),
    )
    private var signInJob: Job? = null
    val state: StateFlow<ProviderAuthUiState> = combine(session.state, authentication.state, local) { source, auth, flow ->
        providerAuthUiState(providerId, source, auth, flow)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, providerAuthUiState(providerId, session.state.value, authentication.state.value, local.value))

    fun signIn() {
        if (local.value.finished || savedState.get<Boolean>("started") == true) return
        savedState["started"] = true
        signInJob = viewModelScope.launch {
            try {
                session.load().handleFailure { error ->
                    local.update { it.copy(error = error) }
                    return@launch
                }
                local.update { it.copy(loaded = true, active = true, error = null) }
                val result = captureResult({ it.message ?: "Sign-in failed." }) {
                    authentication.signIn(providerId, method, draftId)
                }.flatMap { it }
                currentCoroutineContext().ensureActive()
                when (result) {
                    is Result.Success -> {
                        savedState["finished"] = true
                        local.update { it.copy(finished = true, active = false) }
                    }
                    is Result.Failure -> local.update { it.copy(error = result.error, active = false) }
                }
            } finally {
                local.update { it.copy(active = false) }
            }
        }
    }

    suspend fun cancel(): Result<Unit, String> {
        val job = signInJob
        if (draftId == null) {
            job?.cancel()
            return Result.Success(Unit)
        }
        savedState["finished"] = false
        local.update { it.copy(finished = false, error = null) }
        job?.cancelAndJoin()
        return session.discardProvider(draftId)
    }

    fun respond(promptId: String, answer: String): Result<Unit, String> =
        if (local.value.active) authentication.respond(promptId, answer) else Result.Success(Unit)

    fun choose(promptId: String, optionId: String): Result<Unit, String> =
        if (local.value.active) authentication.choose(promptId, optionId) else Result.Success(Unit)

    fun openBrowser(url: String): Result<Unit, String> =
        captureResult("Could not open the browser.") { interaction.openBrowser(url) }.flatMap { it }

    suspend fun copy(value: String): Result<Unit, String> = interaction.copy(value)
}
