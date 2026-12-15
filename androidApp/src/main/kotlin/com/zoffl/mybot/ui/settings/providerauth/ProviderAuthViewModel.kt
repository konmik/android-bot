package com.zoffl.mybot.ui.settings.providerauth

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.gateway.settings.AndroidBrowserLauncher
import com.zoffl.mybot.gateway.settings.AndroidClipboard
import com.zoffl.mybot.gateway.settings.AuthPrompt
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.settings.ProviderAuthState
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
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

sealed interface ProviderAuthUiState {
    val providerName: String

    data class Starting(override val providerName: String) : ProviderAuthUiState

    data class Active(
        override val providerName: String,
        val message: String? = null,
        val url: String? = null,
        val userCode: String? = null,
        val prompt: AuthPrompt? = null,
        val error: String? = null,
        val linkError: String? = null,
    ) : ProviderAuthUiState

    data class Failed(override val providerName: String, val error: String) : ProviderAuthUiState

    data class Finished(override val providerName: String) : ProviderAuthUiState
}

private data class FlowProgress(
    val active: Boolean = false,
    val loaded: Boolean = false,
    val finished: Boolean = false,
    val error: String? = null,
    val linkError: String? = null,
)

private fun providerAuthUiState(
    providerId: String,
    source: ProviderState,
    auth: ProviderAuthState,
    flow: FlowProgress,
): ProviderAuthUiState {
    val catalog = when (source) {
        is Readiness.Ready -> source.state.catalog
        is Readiness.Partial -> source.state.catalog
        Readiness.Loading, Readiness.NotSetUp -> null
    }
    val name = catalog?.providers?.firstOrNull { it.id == providerId }?.name ?: if (flow.loaded) providerId else ""
    if (flow.finished) return ProviderAuthUiState.Finished(name)
    val activeAuth = if (flow.active) auth as? ProviderAuthState.Active else null
    val hasContent = activeAuth != null && (activeAuth.url != null || activeAuth.userCode != null || activeAuth.prompt != null)
    val error = activeAuth?.error ?: flow.error
    return when {
        hasContent -> ProviderAuthUiState.Active(name, activeAuth.message, activeAuth.url, activeAuth.userCode, activeAuth.prompt, error, flow.linkError)
        error != null -> ProviderAuthUiState.Failed(name, error)
        else -> ProviderAuthUiState.Starting(name)
    }
}

class ProviderAuthViewModel(
    private val session: ProviderModelsClient,
    private val authentication: ProviderAuthentication,
    private val browser: AndroidBrowserLauncher,
    private val clipboard: AndroidClipboard,
    private val savedState: SavedStateHandle,
) : ViewModel() {
    private val providerId = savedState.get<String>("provider")!!
    private val method = savedState.get<String>("method")!!
    private val draftId = savedState.get<String>("draft-id")
    private val flow = MutableStateFlow(
        FlowProgress(
            finished = savedState.get<Boolean>("finished") == true,
            error = if (savedState.get<Boolean>("started") == true && savedState.get<Boolean>("finished") != true) {
                "Sign-in was interrupted. Go back and try again."
            } else null,
        ),
    )
    private var signInJob: Job? = null

    val state: StateFlow<ProviderAuthUiState> = combine(session.state, authentication.state, flow) { source, auth, local ->
        providerAuthUiState(providerId, source, auth, local)
    }.stateIn(
        viewModelScope,
        SharingStarted.Eagerly,
        providerAuthUiState(providerId, session.state.value, authentication.state.value, flow.value),
    )

    init {
        viewModelScope.launch {
            combine(flow.map { it.active }.distinctUntilChanged(), authentication.state) { active, auth ->
                val activeAuth = if (active) auth as? ProviderAuthState.Active else null
                if (activeAuth?.eventType == "auth_url") activeAuth.url else null
            }.distinctUntilChanged().collect { url ->
                if (url != null) {
                    val result = openBrowser(url)
                    if (result is Result.Failure) flow.update { it.copy(linkError = result.error) }
                }
            }
        }
        if (savedState.get<Boolean>("finished") != true && savedState.get<Boolean>("started") != true) {
            savedState["started"] = true
            signInJob = viewModelScope.launch { runSignIn() }
        }
    }

    private suspend fun runSignIn() {
        try {
            session.load().handleFailure { error ->
                flow.update { it.copy(error = error) }
                return
            }
            flow.update { it.copy(loaded = true, active = true, error = null) }
            val result = captureResult({ it.message ?: "Sign-in failed." }) {
                authentication.signIn(providerId, method, draftId)
            }.flatMap { it }
            currentCoroutineContext().ensureActive()
            when (result) {
                is Result.Success -> {
                    savedState["finished"] = true
                    flow.update { it.copy(finished = true, active = false) }
                }
                is Result.Failure -> flow.update { it.copy(error = result.error, active = false) }
            }
        } finally {
            flow.update { it.copy(active = false) }
        }
    }

    suspend fun cancel(): Result<Unit, String> {
        val job = signInJob
        savedState["finished"] = false
        flow.update { it.copy(finished = false, error = null) }
        job?.cancelAndJoin()
        return if (draftId == null) Result.Success(Unit) else session.discardProvider(draftId)
    }

    fun respond(answer: String): Result<Unit, String> = authentication.respond(answer)

    fun choose(optionId: String): Result<Unit, String> = authentication.choose(optionId)

    suspend fun openBrowser(url: String): Result<Unit, String> =
        captureResult("Could not open the browser.") { browser.openBrowser(url) }.flatMap { it }

    suspend fun copy(value: String): Result<Unit, String> = clipboard.copy(value)
}
