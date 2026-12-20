package com.zoffl.mybot.ui.settings.providerauth

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.gateway.settings.AndroidBrowserLauncher
import com.zoffl.mybot.gateway.settings.AndroidClipboard
import com.zoffl.mybot.gateway.settings.AuthPrompt
import com.zoffl.mybot.stateful.settings.ProviderAuthState
import com.zoffl.mybot.stateful.settings.ProviderAuthentication
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.ProviderState
import com.zoffl.mybot.stateful.settings.catalog
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.stateful
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

data class ProviderAuthProgress(
    val active: Boolean = false,
    val loaded: Boolean = false,
    val finished: Boolean = false,
    val error: String? = null,
    val linkError: String? = null,
)

sealed interface ProviderAuthUiState {
    data class Starting(
        val providerName: String,
        val progress: ProviderAuthProgress = ProviderAuthProgress(),
    ) : ProviderAuthUiState

    data class Active(
        val providerName: String,
        val message: String? = null,
        val url: String? = null,
        val userCode: String? = null,
        val prompt: AuthPrompt? = null,
        val error: String? = null,
        val linkError: String? = null,
        val progress: ProviderAuthProgress = ProviderAuthProgress(),
    ) : ProviderAuthUiState

    data class Failed(
        val providerName: String,
        val error: String,
        val progress: ProviderAuthProgress = ProviderAuthProgress(),
    ) : ProviderAuthUiState

    data class Finished(
        val providerName: String,
        val progress: ProviderAuthProgress = ProviderAuthProgress(),
    ) : ProviderAuthUiState
}

val ProviderAuthUiState.providerName: String
    get() = when (this) {
        is ProviderAuthUiState.Starting -> providerName
        is ProviderAuthUiState.Active -> providerName
        is ProviderAuthUiState.Failed -> providerName
        is ProviderAuthUiState.Finished -> providerName
    }

val ProviderAuthUiState.progress: ProviderAuthProgress
    get() = when (this) {
        is ProviderAuthUiState.Starting -> progress
        is ProviderAuthUiState.Active -> progress
        is ProviderAuthUiState.Failed -> progress
        is ProviderAuthUiState.Finished -> progress
    }

private fun providerAuthUiState(
    providerId: String,
    source: ProviderState,
    auth: ProviderAuthState,
    flow: ProviderAuthProgress,
): ProviderAuthUiState {
    val catalog = source.catalog()
    val name = catalog?.providers?.firstOrNull { it.id == providerId }?.name ?: if (flow.loaded) providerId else ""
    if (flow.finished) return ProviderAuthUiState.Finished(name, flow)
    val activeAuth = if (flow.active) auth as? ProviderAuthState.Active else null
    val hasContent = activeAuth != null && (activeAuth.url != null || activeAuth.userCode != null || activeAuth.prompt != null)
    val error = activeAuth?.error ?: flow.error
    return when {
        hasContent -> ProviderAuthUiState.Active(name, activeAuth.message, activeAuth.url, activeAuth.userCode, activeAuth.prompt, error, flow.linkError, flow)
        error != null -> ProviderAuthUiState.Failed(name, error, flow)
        else -> ProviderAuthUiState.Starting(name, flow)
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
    private var signInJob: Job? = null

    private val stateful: Stateful<ProviderAuthUiState> = stateful(
        scope = viewModelScope,
        initial = providerAuthUiState(
            providerId = providerId,
            source = session.state.value,
            auth = authentication.state.value,
            flow = ProviderAuthProgress(
                finished = savedState.get<Boolean>("finished") == true,
                error = if (savedState.get<Boolean>("started") == true && savedState.get<Boolean>("finished") != true) {
                    "Sign-in was interrupted. Go back and try again."
                } else null,
            ),
        ),
        reduce = { (source, auth) -> providerAuthUiState(providerId, source, auth, progress) },
        combined = combine(session.state, authentication.state, ::Pair),
    )
    val state: StateFlow<ProviderAuthUiState> = stateful.state

    init {
        if (savedState.get<Boolean>("finished") != true && savedState.get<Boolean>("started") != true) {
            savedState["started"] = true
            signInJob = viewModelScope.launch { runSignIn() }
        }
    }

    private fun updateProgress(transform: (ProviderAuthProgress) -> ProviderAuthProgress) {
        val source = session.state.value
        val auth = authentication.state.value
        stateful.update { providerAuthUiState(providerId, source, auth, transform(progress)) }
    }

    private suspend fun runSignIn() {
        try {
            session.load().handleFailure { error ->
                updateProgress { it.copy(error = error) }
                return
            }
            updateProgress { it.copy(loaded = true, active = true, error = null) }
            val result = coroutineScope {
                val urlOpener = launch(start = CoroutineStart.UNDISPATCHED) {
                    authentication.state
                        .map { auth -> (auth as? ProviderAuthState.Active)?.takeIf { it.eventType == "auth_url" }?.url }
                        .distinctUntilChanged()
                        .collect { url ->
                            if (url != null) {
                                val opened = openBrowser(url)
                                if (opened is Result.Failure) updateProgress { it.copy(linkError = opened.error) }
                            }
                        }
                }
                try {
                    captureResult({ it.message ?: "Sign-in failed." }) {
                        authentication.signIn(providerId, method, draftId)
                    }.flatMap { it }
                } finally {
                    urlOpener.cancel()
                }
            }
            currentCoroutineContext().ensureActive()
            when (result) {
                is Result.Success -> {
                    savedState["finished"] = true
                    updateProgress { it.copy(finished = true, active = false) }
                }
                is Result.Failure -> updateProgress { it.copy(error = result.error, active = false) }
            }
        } finally {
            updateProgress { it.copy(active = false) }
        }
    }

    suspend fun cancel(): Result<Unit, String> {
        val job = signInJob
        savedState["finished"] = false
        updateProgress { it.copy(finished = false, error = null) }
        job?.cancelAndJoin()
        return if (draftId == null) Result.Success(Unit) else session.discardProvider(draftId)
    }

    fun respond(answer: String): Result<Unit, String> = authentication.respond(answer)

    fun choose(optionId: String): Result<Unit, String> = authentication.choose(optionId)

    suspend fun openBrowser(url: String): Result<Unit, String> =
        captureResult("Could not open the browser.") { browser.openBrowser(url) }.flatMap { it }

    suspend fun copy(value: String): Result<Unit, String> = clipboard.copy(value)
}
