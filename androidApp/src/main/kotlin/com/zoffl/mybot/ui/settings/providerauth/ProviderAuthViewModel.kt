package com.zoffl.mybot.ui.settings.providerauth

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.R
import com.zoffl.mybot.gateway.settings.AndroidBrowserLauncher
import com.zoffl.mybot.gateway.settings.AndroidClipboard
import com.zoffl.mybot.gateway.settings.AuthPrompt
import com.zoffl.mybot.gateway.settings.ModelProvider
import com.zoffl.mybot.stateful.settings.ProviderAuthState
import com.zoffl.mybot.stateful.settings.ProviderAuthentication
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.ProviderState
import com.zoffl.mybot.stateful.settings.catalog
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.UiText
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.fold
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
    val error: UiText? = null,
    val linkError: UiText? = null,
)

sealed interface ProviderAuthUiState {
    data class Starting(
        val providerName: String,
        val progress: ProviderAuthProgress = ProviderAuthProgress(),
    ) : ProviderAuthUiState

    data class Active(
        val providerName: String,
        val message: UiText? = null,
        val url: String? = null,
        val userCode: String? = null,
        val prompt: AuthPrompt? = null,
        val error: UiText? = null,
        val linkError: UiText? = null,
        val progress: ProviderAuthProgress = ProviderAuthProgress(),
    ) : ProviderAuthUiState

    data class Failed(
        val providerName: String,
        val error: UiText,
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

private fun findProviderName(providers: List<ModelProvider>?, providerId: String): String? {
    if (providers == null) return null
    for (provider in providers) {
        if (provider.id == providerId) return provider.name
    }
    return null
}

private fun resolveProviderName(
    providerId: String,
    source: ProviderState,
    loaded: Boolean,
): String = findProviderName(source.catalog()?.providers, providerId)
    ?: if (loaded) providerId else ""

private fun activeAuthFor(flow: ProviderAuthProgress, auth: ProviderAuthState): ProviderAuthState.Active? =
    if (flow.active && auth is ProviderAuthState.Active) auth else null

private fun hasAuthContent(auth: ProviderAuthState.Active): Boolean =
    auth.url != null || auth.userCode != null || auth.prompt != null

private fun resolveAuthError(activeAuth: ProviderAuthState.Active?, flow: ProviderAuthProgress): UiText? =
    activeAuth?.error?.let(UiText::Literal) ?: flow.error

private fun nonActiveAuthState(
    name: String,
    error: UiText?,
    flow: ProviderAuthProgress,
): ProviderAuthUiState = if (error != null) {
    ProviderAuthUiState.Failed(name, error, flow)
} else {
    ProviderAuthUiState.Starting(name, flow)
}

private fun activeOrFallbackState(
    name: String,
    activeAuth: ProviderAuthState.Active?,
    flow: ProviderAuthProgress,
): ProviderAuthUiState {
    val error = resolveAuthError(activeAuth, flow)
    if (activeAuth != null && hasAuthContent(activeAuth)) {
        return ProviderAuthUiState.Active(
            name,
            activeAuth.message,
            activeAuth.url,
            activeAuth.userCode,
            activeAuth.prompt,
            error,
            flow.linkError,
            flow,
        )
    }
    return nonActiveAuthState(name, error, flow)
}

private fun providerAuthUiState(
    providerId: String,
    source: ProviderState,
    auth: ProviderAuthState,
    flow: ProviderAuthProgress,
): ProviderAuthUiState {
    val name = resolveProviderName(providerId, source, flow.loaded)
    if (flow.finished) return ProviderAuthUiState.Finished(name, flow)
    return activeOrFallbackState(name, activeAuthFor(flow, auth), flow)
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
                    UiText.Resource(R.string.provider_auth_interrupted)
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
                val uiError = error.takeIf(String::isNotBlank)?.let(UiText::Literal)
                    ?: UiText.Resource(R.string.provider_selection_error_load)
                updateProgress { it.copy(error = uiError) }
                return
            }
            updateProgress { it.copy(loaded = true, active = true, error = null) }
            val result = coroutineScope {
                val urlOpener = launch(start = CoroutineStart.UNDISPATCHED) {
                    authentication.state
                        .map { auth -> (auth as? ProviderAuthState.Active)?.takeIf { it.eventType == "auth_url" }?.url }
                        .distinctUntilChanged()
                        .collect { url ->
                            if (url != null) openAuthUrl(url)
                        }
                }
                try {
                    captureResult({ it.message?.let(UiText::Literal) ?: UiText.Resource(R.string.provider_auth_failed) }) {
                        authentication.signIn(providerId, method, draftId).fold(
                            onSuccess = { Result.Success(it) },
                            onFailure = { Result.Failure(UiText.Literal(it)) },
                        )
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

    private suspend fun openAuthUrl(url: String) {
        recordLinkError(openBrowser(url))
    }

    private fun recordLinkError(opened: Result<Unit, UiText>) {
        if (opened is Result.Failure) updateProgress { it.copy(linkError = opened.error) }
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

    suspend fun openBrowser(url: String): Result<Unit, UiText> =
        captureResult({ UiText.Resource(R.string.provider_auth_open_browser_error) }) {
            browser.openBrowser(url).fold(
                onSuccess = { Result.Success(it) },
                onFailure = { Result.Failure(UiText.Literal(it)) },
            )
        }.flatMap { it }

    suspend fun copy(value: String): Result<Unit, String> = clipboard.copy(value)
}
