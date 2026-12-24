package com.zoffl.android.bot.ui.settings.providerauth

import androidx.annotation.StringRes
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.android.bot.R
import com.zoffl.android.bot.gateway.settings.AndroidBrowserLauncher
import com.zoffl.android.bot.gateway.settings.AndroidClipboard
import com.zoffl.android.bot.gateway.settings.AuthPrompt
import com.zoffl.android.bot.gateway.settings.ProviderAuthLinkMode
import com.zoffl.android.bot.service.analytics.AnalyticsTracker
import com.zoffl.android.bot.stateful.settings.ActiveAuthPrompt
import com.zoffl.android.bot.stateful.settings.ProviderAuthState
import com.zoffl.android.bot.stateful.settings.ProviderAuthentication
import com.zoffl.android.bot.stateful.settings.ProviderModelsClient
import com.zoffl.android.bot.stateful.settings.ProviderState
import com.zoffl.android.bot.stateful.settings.catalog
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.UiText
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.flatMap
import com.zoffl.android.bot.util.fold
import com.zoffl.android.bot.util.handleFailure
import java.util.UUID
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch

sealed interface ProviderAuthCopyFeedback {
    data class Copied(val message: UiText) : ProviderAuthCopyFeedback
    data class Failed(val error: UiText) : ProviderAuthCopyFeedback
}

data class ProviderAuthUrlState(
    val url: String,
    val copyFeedback: ProviderAuthCopyFeedback? = null,
    val browserError: UiText? = null,
)

data class ProviderAuthPromptState(
    val id: String,
    val prompt: AuthPrompt,
    val submitting: Boolean = false,
    val error: UiText? = null,
)

sealed interface ProviderAuthStage {
    data object Starting : ProviderAuthStage

    data class Active(
        val message: UiText? = null,
        val userCode: String? = null,
        val urlAction: ProviderAuthUrlState? = null,
        val prompt: ProviderAuthPromptState? = null,
    ) : ProviderAuthStage

    data class Failed(val error: UiText) : ProviderAuthStage
    data object Cancelling : ProviderAuthStage
    data object Cancelled : ProviderAuthStage
    data object Finished : ProviderAuthStage
}

data class ProviderAuthUiState(
    val providerName: String?,
    val stage: ProviderAuthStage,
)

private data class CopyKey(val url: String, val userCode: String?)

private data class ScopedBrowserError(val url: String, val error: UiText)

private data class ScopedCopyFeedback(val key: CopyKey, val feedback: ProviderAuthCopyFeedback)

private sealed interface AuthLifecyclePhase {
    data class Running(
        val token: String,
        val signInStarted: Boolean = false,
        val browserError: ScopedBrowserError? = null,
        val copyFeedback: ScopedCopyFeedback? = null,
    ) : AuthLifecyclePhase
    data class Failed(val error: UiText, val needsDiscard: Boolean) : AuthLifecyclePhase
    data object Cancelling : AuthLifecyclePhase
    data object Cancelled : AuthLifecyclePhase
    data object Finished : AuthLifecyclePhase
}

private data class ProviderAuthInternals(
    val providerState: ProviderState,
    val authState: ProviderAuthState,
    val phase: AuthLifecyclePhase,
)

private fun resolveProviderName(providerId: String, source: ProviderState): String? {
    val catalog = source.catalog() ?: return null
    return catalog.providers.firstOrNull { it.id == providerId }?.name ?: providerId
}

private fun ownedActiveAuth(token: String, auth: ProviderAuthState): ProviderAuthState.Active? =
    if (auth is ProviderAuthState.Active && auth.sessionToken == token) auth else null

private fun hasAuthContent(auth: ProviderAuthState.Active): Boolean =
    auth.message != null || auth.url != null || auth.userCode != null || auth.activePrompt != null

private fun projectUrlState(
    auth: ProviderAuthState.Active,
    running: AuthLifecyclePhase.Running,
): ProviderAuthUrlState? {
    val url = auth.url ?: return null
    return ProviderAuthUrlState(
        url = url,
        copyFeedback = matchingCopyFeedback(running.copyFeedback, url, auth.userCode),
        browserError = matchingBrowserError(running.browserError, url),
    )
}

private fun matchingCopyFeedback(
    scoped: ScopedCopyFeedback?,
    url: String,
    userCode: String?,
): ProviderAuthCopyFeedback? {
    if (scoped == null || scoped.key.url != url) return null
    return scoped.feedback.takeIf { matchesCopyUserCode(scoped.key.userCode, userCode) }
}

private fun matchesCopyUserCode(scopedCode: String?, currentCode: String?): Boolean =
    scopedCode == null || scopedCode == currentCode

private fun matchingBrowserError(scoped: ScopedBrowserError?, url: String): UiText? =
    if (scoped != null && scoped.url == url) scoped.error else null

private fun projectPromptState(activePrompt: ActiveAuthPrompt): ProviderAuthPromptState = ProviderAuthPromptState(
    id = activePrompt.id,
    prompt = activePrompt.prompt,
    submitting = activePrompt.submitting,
    error = activePrompt.error?.let(UiText::Literal),
)

private fun projectAuthStage(
    auth: ProviderAuthState,
    phase: AuthLifecyclePhase,
): ProviderAuthStage = when (phase) {
    AuthLifecyclePhase.Cancelled -> ProviderAuthStage.Cancelled
    AuthLifecyclePhase.Cancelling -> ProviderAuthStage.Cancelling
    AuthLifecyclePhase.Finished -> ProviderAuthStage.Finished
    is AuthLifecyclePhase.Failed -> ProviderAuthStage.Failed(phase.error)
    is AuthLifecyclePhase.Running -> projectRunningAuthStage(auth, phase)
}

private fun projectRunningAuthStage(auth: ProviderAuthState, phase: AuthLifecyclePhase.Running): ProviderAuthStage {
    val activeAuth = ownedActiveAuth(phase.token, auth)
    if (activeAuth == null || !hasAuthContent(activeAuth)) return ProviderAuthStage.Starting
    return ProviderAuthStage.Active(
        message = activeAuth.message,
        userCode = activeAuth.userCode,
        urlAction = projectUrlState(activeAuth, phase),
        prompt = activeAuth.activePrompt?.let(::projectPromptState),
    )
}

private fun projectProviderAuthUiState(providerId: String, internals: ProviderAuthInternals): ProviderAuthUiState =
    ProviderAuthUiState(
        providerName = resolveProviderName(providerId, internals.providerState),
        stage = projectAuthStage(internals.authState, internals.phase),
    )

private fun initialAuthPhase(savedState: SavedStateHandle): AuthLifecyclePhase = when {
    savedState.get<Boolean>("cancelled") == true -> AuthLifecyclePhase.Cancelled
    savedState.get<Boolean>("finished") == true -> AuthLifecyclePhase.Finished
    savedState.get<Boolean>("started") == true -> AuthLifecyclePhase.Failed(
        error = UiText.Resource(R.string.provider_auth_interrupted),
        needsDiscard = false,
    )
    else -> AuthLifecyclePhase.Running(token = UUID.randomUUID().toString())
}

class ProviderAuthViewModel(
    private val session: ProviderModelsClient,
    private val authentication: ProviderAuthentication,
    private val browser: AndroidBrowserLauncher,
    private val clipboard: AndroidClipboard,
    private val savedState: SavedStateHandle,
    private val analytics: AnalyticsTracker,
) : ViewModel() {
    private val providerId = savedState.get<String>("provider")!!
    private val method = savedState.get<String>("method")!!
    private val draftId = savedState.get<String>("draft-id")
    private var signInJob: Job? = null

    private val internals = MutableStateFlow(
        ProviderAuthInternals(
            providerState = session.state.value,
            authState = authentication.state.value,
            phase = initialAuthPhase(savedState),
        ),
    )
    val state: StateFlow<ProviderAuthUiState> = internals
        .map { projectProviderAuthUiState(providerId, it) }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, projectProviderAuthUiState(providerId, internals.value))

    init {
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            combine(session.state, authentication.state, ::Pair).collect { (providerState, authState) ->
                internals.update { it.copy(providerState = providerState, authState = authState) }
            }
        }
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            internals.map { it.phase }.distinctUntilChanged().collect { phase ->
                when (phase) {
                    AuthLifecyclePhase.Finished -> savedState["finished"] = true
                    AuthLifecyclePhase.Cancelled -> savedState["cancelled"] = true
                    else -> Unit
                }
            }
        }
        (internals.value.phase as? AuthLifecyclePhase.Running)?.let { running ->
            savedState["started"] = true
            signInJob = viewModelScope.launch { runSignIn(running.token) }
        }
    }

    private fun hasConnectedDraft(): Boolean =
        draftId != null && internals.value.providerState.catalog()?.connectedDraftId == draftId

    private fun runningToken(): String? = (internals.value.phase as? AuthLifecyclePhase.Running)?.token

    private suspend fun runSignIn(token: String) {
        if (!loadSessionForSignIn(token)) return
        currentCoroutineContext().ensureActive()
        if (!markSignInStarted(token)) return
        val result = executeSignInWithBrowserOpener(token)
        currentCoroutineContext().ensureActive()
        applySignInOutcome(token, result)
    }

    private suspend fun loadSessionForSignIn(token: String): Boolean {
        val loaded = captureResult({ it.message.orEmpty() }) { session.load() }.flatMap { it }
        loaded.handleFailure { error ->
            failRunning(token, nonBlankUiText(error, R.string.provider_selection_error_load), needsDiscard = false)
            return false
        }
        return true
    }

    private fun markSignInStarted(token: String): Boolean {
        val started = updatePhaseAndGet { current ->
            if (isRunningToken(current, token)) (current as AuthLifecyclePhase.Running).copy(signInStarted = true) else current
        }
        return isRunningToken(started, token)
    }

    private suspend fun executeSignInWithBrowserOpener(token: String): Result<Unit, UiText> = coroutineScope {
        val urlOpener = launch(start = CoroutineStart.UNDISPATCHED) { observeBrowserUrls(token) }
        try {
            captureResult({ it.message?.let(UiText::Literal) ?: UiText.Resource(R.string.provider_auth_failed) }) {
                authentication.signIn(providerId, method, draftId, sessionToken = token).fold(
                    onSuccess = { Result.Success(it) },
                    onFailure = { Result.Failure(UiText.Literal(it)) },
                )
            }.flatMap { it }
        } finally {
            urlOpener.cancel()
        }
    }

    private suspend fun observeBrowserUrls(token: String) {
        authentication.state
            .map { auth -> browserUrlFor(token, auth) }
            .distinctUntilChanged()
            .collect { url -> if (url != null) performOpenBrowser(url, token) }
    }

    private fun browserUrlFor(token: String, auth: ProviderAuthState): String? {
        val active = ownedActiveAuth(token, auth) ?: return null
        return active.url.takeIf { active.linkMode == ProviderAuthLinkMode.BrowserUrl }
    }

    private fun applySignInOutcome(token: String, result: Result<Unit, UiText>) {
        when (result) {
            is Result.Success -> finishSignInIfActive(token)
            is Result.Failure -> failRunning(token, result.error, needsDiscard = hasConnectedDraft())
        }
    }

    private fun finishSignInIfActive(token: String) {
        val previous = internals.getAndUpdate { current ->
            val phase = if (isRunningToken(current.phase, token)) AuthLifecyclePhase.Finished else current.phase
            current.copy(phase = phase)
        }.phase
        if (isRunningToken(previous, token)) {
            analytics.trackProviderAuthCompleted(method)
        }
    }

    private fun failRunning(token: String, error: UiText, needsDiscard: Boolean) {
        updatePhase { current ->
            if (isRunningToken(current, token)) AuthLifecyclePhase.Failed(error, needsDiscard) else current
        }
    }

    private fun isRunningToken(phase: AuthLifecyclePhase, token: String): Boolean =
        phase is AuthLifecyclePhase.Running && phase.token == token

    private fun nonBlankUiText(message: String, @StringRes fallbackRes: Int): UiText =
        if (message.isBlank()) UiText.Resource(fallbackRes) else UiText.Literal(message)

    fun cancel() {
        val initialNeedsDiscard = claimCancel() ?: return
        var launched = false
        try {
            viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
                launched = true
                runCancelTask(initialNeedsDiscard)
            }
        } finally {
            if (!launched) failCancelling(initialNeedsDiscard)
        }
    }

    private fun claimCancel(): Boolean? {
        val connectedDraft = hasConnectedDraft()
        val previous = internals.getAndUpdate { current ->
            current.copy(phase = transitionPhaseToCancelling(current.phase))
        }.phase
        return initialCancelDiscardFor(previous, connectedDraft)
    }

    private fun transitionPhaseToCancelling(phase: AuthLifecyclePhase): AuthLifecyclePhase = when (phase) {
        is AuthLifecyclePhase.Running, is AuthLifecyclePhase.Failed -> AuthLifecyclePhase.Cancelling
        AuthLifecyclePhase.Cancelling, AuthLifecyclePhase.Cancelled, AuthLifecyclePhase.Finished -> phase
    }

    private fun initialCancelDiscardFor(previous: AuthLifecyclePhase, connectedDraft: Boolean): Boolean? = when (previous) {
        is AuthLifecyclePhase.Running -> hasDraftToDiscard(previous.signInStarted, connectedDraft)
        is AuthLifecyclePhase.Failed -> hasDraftToDiscard(previous.needsDiscard, connectedDraft)
        AuthLifecyclePhase.Cancelling, AuthLifecyclePhase.Cancelled, AuthLifecyclePhase.Finished -> null
    }

    private fun hasDraftToDiscard(startedOrDirty: Boolean, connectedDraft: Boolean): Boolean =
        draftId != null && (startedOrDirty || connectedDraft)

    private suspend fun runCancelTask(initialNeedsDiscard: Boolean) {
        val result = captureResult({ Unit }) { performCancelWork(initialNeedsDiscard) }
        when (result) {
            is Result.Success -> applyCancelDiscardOutcome(result.value)
            is Result.Failure -> failCancelling(hasDraftToDiscard(initialNeedsDiscard, hasConnectedDraft()))
        }
    }

    private suspend fun performCancelWork(initialNeedsDiscard: Boolean): Result<Unit, String> {
        signInJob?.cancelAndJoin()
        val shouldDiscard = hasDraftToDiscard(initialNeedsDiscard, hasConnectedDraft())
        val discarded = discardDraftIfNeeded(shouldDiscard)
        currentCoroutineContext().ensureActive()
        return discarded
    }

    private suspend fun discardDraftIfNeeded(shouldDiscard: Boolean): Result<Unit, String> {
        val discardTarget = targetDraftToDiscard(shouldDiscard) ?: return Result.Success(Unit)
        return captureResult({ it.message.orEmpty() }) { session.discardProvider(discardTarget) }.flatMap { it }
    }

    private fun targetDraftToDiscard(shouldDiscard: Boolean): String? =
        if (shouldDiscard) draftId else null

    private fun applyCancelDiscardOutcome(discarded: Result<Unit, String>) {
        when (discarded) {
            is Result.Success -> updatePhase { current ->
                if (current == AuthLifecyclePhase.Cancelling) AuthLifecyclePhase.Cancelled else current
            }
            is Result.Failure -> {
                val uiError = nonBlankUiText(discarded.error, R.string.provider_auth_failed)
                updatePhase { current ->
                    if (current == AuthLifecyclePhase.Cancelling) AuthLifecyclePhase.Failed(uiError, needsDiscard = true) else current
                }
            }
        }
    }

    private fun failCancelling(needsDiscard: Boolean) {
        updatePhase { current ->
            if (current == AuthLifecyclePhase.Cancelling) {
                AuthLifecyclePhase.Failed(UiText.Resource(R.string.provider_auth_failed), needsDiscard)
            } else {
                current
            }
        }
    }

    fun respond(answer: String): Result<Unit, String> {
        val token = runningToken() ?: return Result.Failure("Authentication is not active.")
        return authentication.respond(answer, token)
    }

    fun choose(optionId: String): Result<Unit, String> {
        val token = runningToken() ?: return Result.Failure("Authentication is not active.")
        return authentication.choose(optionId, token)
    }

    suspend fun openBrowserAndCopyCode(url: String, userCode: String? = null) {
        val token = runningToken() ?: return
        val copyKey = CopyKey(url, userCode)
        if (userCode != null) performCopy(userCode, R.string.provider_auth_code_copied, copyKey, token)
        performOpenBrowser(url, token)
    }

    suspend fun copyUrl(url: String) {
        val token = runningToken() ?: return
        performCopy(url, R.string.provider_auth_url_copied, CopyKey(url, userCode = null), token)
    }

    private suspend fun performOpenBrowser(url: String, token: String) {
        updatePhase { current ->
            if (current is AuthLifecyclePhase.Running && current.token == token) current.copy(browserError = null) else current
        }
        val result = captureResult({ UiText.Resource(R.string.provider_auth_open_browser_error) }) {
            browser.openBrowser(url).fold(
                onSuccess = { Result.Success(it) },
                onFailure = { Result.Failure(UiText.Literal(it)) },
            )
        }.flatMap { it }
        currentCoroutineContext().ensureActive()
        updatePhase { current ->
            if (current !is AuthLifecyclePhase.Running || current.token != token) current
            else when (result) {
                is Result.Success -> current.copy(browserError = null)
                is Result.Failure -> current.copy(browserError = ScopedBrowserError(url, result.error))
            }
        }
    }

    private suspend fun performCopy(value: String, @StringRes successRes: Int, key: CopyKey, token: String) {
        val result = captureResult({ it.message.orEmpty() }) { clipboard.copy(value) }.flatMap { it }
        currentCoroutineContext().ensureActive()
        val feedback = copyFeedbackOf(result, successRes)
        updatePhase { current ->
            if (isRunningToken(current, token)) (current as AuthLifecyclePhase.Running).copy(copyFeedback = ScopedCopyFeedback(key, feedback))
            else current
        }
    }

    private fun copyFeedbackOf(result: Result<Unit, String>, @StringRes successRes: Int): ProviderAuthCopyFeedback = when (result) {
        is Result.Success -> ProviderAuthCopyFeedback.Copied(UiText.Resource(successRes))
        is Result.Failure -> ProviderAuthCopyFeedback.Failed(nonBlankUiText(result.error, R.string.provider_auth_failed))
    }

    private fun updatePhase(transform: (AuthLifecyclePhase) -> AuthLifecyclePhase) {
        internals.update { current -> current.copy(phase = transform(current.phase)) }
    }

    private fun updatePhaseAndGet(transform: (AuthLifecyclePhase) -> AuthLifecyclePhase): AuthLifecyclePhase =
        internals.updateAndGet { current -> current.copy(phase = transform(current.phase)) }.phase
}
