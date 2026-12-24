package com.zoffl.mybot.ui.settings.providerauth

import androidx.annotation.StringRes
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.R
import com.zoffl.mybot.gateway.settings.AndroidBrowserLauncher
import com.zoffl.mybot.gateway.settings.AndroidClipboard
import com.zoffl.mybot.gateway.settings.AuthPrompt
import com.zoffl.mybot.gateway.settings.ModelProvider
import com.zoffl.mybot.gateway.settings.ProviderAuthLinkMode
import com.zoffl.mybot.stateful.settings.ActiveAuthPrompt
import com.zoffl.mybot.stateful.settings.ProviderAuthState
import com.zoffl.mybot.stateful.settings.ProviderAuthentication
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.ProviderState
import com.zoffl.mybot.stateful.settings.catalog
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.UiText
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.fold
import com.zoffl.mybot.util.handleFailure
import java.util.UUID
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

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

private fun findProviderName(providers: List<ModelProvider>?, providerId: String): String? {
    if (providers == null) return null
    for (provider in providers) {
        if (provider.id == providerId) return provider.name
    }
    return null
}

private fun resolveProviderName(providerId: String, source: ProviderState): String? {
    val catalog = source.catalog()
    return findProviderName(catalog?.providers, providerId) ?: if (catalog != null) providerId else null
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
    val copyKey = CopyKey(url, auth.userCode)
    return ProviderAuthUrlState(
        url = url,
        copyFeedback = running.copyFeedback?.takeIf { it.key == copyKey }?.feedback,
        browserError = running.browserError?.takeIf { it.url == url }?.error,
    )
}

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
    is AuthLifecyclePhase.Running -> {
        val activeAuth = ownedActiveAuth(phase.token, auth)
        if (activeAuth != null && hasAuthContent(activeAuth)) {
            ProviderAuthStage.Active(
                message = activeAuth.message,
                userCode = activeAuth.userCode,
                urlAction = projectUrlState(activeAuth, phase),
                prompt = activeAuth.activePrompt?.let(::projectPromptState),
            )
        } else {
            ProviderAuthStage.Starting
        }
    }
}

private fun projectProviderAuthUiState(
    providerId: String,
    source: ProviderState,
    auth: ProviderAuthState,
    phase: AuthLifecyclePhase,
): ProviderAuthUiState = ProviderAuthUiState(
    providerName = resolveProviderName(providerId, source),
    stage = projectAuthStage(auth, phase),
)

@OptIn(ExperimentalForInheritanceCoroutinesApi::class)
private class DerivedProviderAuthUiStateFlow(
    private val providerId: String,
    private val providerState: StateFlow<ProviderState>,
    private val authState: StateFlow<ProviderAuthState>,
    private val phaseState: StateFlow<AuthLifecyclePhase>,
) : StateFlow<ProviderAuthUiState> {
    override val value: ProviderAuthUiState
        get() = projectProviderAuthUiState(providerId, providerState.value, authState.value, phaseState.value)

    override val replayCache: List<ProviderAuthUiState>
        get() = listOf(value)

    override suspend fun collect(collector: FlowCollector<ProviderAuthUiState>): Nothing {
        combine(providerState, authState, phaseState) { source, auth, phase ->
            projectProviderAuthUiState(providerId, source, auth, phase)
        }.distinctUntilChanged().collect(collector)
        awaitCancellation()
    }
}

private fun initialAuthPhase(savedState: SavedStateHandle, initialToken: String?): AuthLifecyclePhase = when {
    savedState.get<Boolean>("cancelled") == true -> AuthLifecyclePhase.Cancelled
    savedState.get<Boolean>("finished") == true -> AuthLifecyclePhase.Finished
    savedState.get<Boolean>("started") == true -> AuthLifecyclePhase.Failed(
        error = UiText.Resource(R.string.provider_auth_interrupted),
        needsDiscard = false,
    )
    else -> AuthLifecyclePhase.Running(token = initialToken!!)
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
    private val browserGate = Mutex()
    private val copyGate = Mutex()
    private val linkJobLock = Any()
    private var browserJob: Job? = null
    private var copyJob: Job? = null
    private var signInJob: Job? = null

    private val initialToken: String? =
        if (savedState.get<Boolean>("cancelled") != true &&
            savedState.get<Boolean>("finished") != true &&
            savedState.get<Boolean>("started") != true
        ) {
            UUID.randomUUID().toString()
        } else {
            null
        }
    private val phase = MutableStateFlow(initialAuthPhase(savedState, initialToken))
    val state: StateFlow<ProviderAuthUiState> = DerivedProviderAuthUiStateFlow(
        providerId,
        session.state,
        authentication.state,
        phase,
    )

    init {
        initialToken?.let { token ->
            savedState["started"] = true
            signInJob = viewModelScope.launch { runSignIn(token) }
        }
    }

    private fun hasConnectedDraft(): Boolean =
        draftId != null && session.state.value.catalog()?.connectedDraftId == draftId

    private fun runningToken(): String? = (phase.value as? AuthLifecyclePhase.Running)?.token

    private fun cancelLinkJobs() {
        val (browserTask, copyTask) = synchronized(linkJobLock) {
            val existingBrowser = browserJob
            val existingCopy = copyJob
            browserJob = null
            copyJob = null
            existingBrowser to existingCopy
        }
        browserTask?.cancel()
        copyTask?.cancel()
    }

    private suspend fun runSignIn(token: String) {
        try {
            session.load().handleFailure { error ->
                val uiError = error.takeIf(String::isNotBlank)?.let(UiText::Literal)
                    ?: UiText.Resource(R.string.provider_selection_error_load)
                phase.update { current ->
                    if (current is AuthLifecyclePhase.Running && current.token == token) {
                        AuthLifecyclePhase.Failed(uiError, needsDiscard = false)
                    } else {
                        current
                    }
                }
                return
            }
            currentCoroutineContext().ensureActive()
            val started = phase.updateAndGet { current ->
                if (current is AuthLifecyclePhase.Running && current.token == token) {
                    current.copy(signInStarted = true)
                } else {
                    current
                }
            }
            if ((started as? AuthLifecyclePhase.Running)?.token != token) return
            val result = coroutineScope {
                val urlOpener = launch(start = CoroutineStart.UNDISPATCHED) {
                    authentication.state
                        .map { auth ->
                            val active = ownedActiveAuth(token, auth)
                            active?.takeIf { it.linkMode == ProviderAuthLinkMode.BrowserUrl }?.url
                        }
                        .distinctUntilChanged()
                        .collect { url ->
                            if (url != null) performOpenBrowser(url, token)
                        }
                }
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
            currentCoroutineContext().ensureActive()
            when (result) {
                is Result.Success -> {
                    val updated = phase.updateAndGet { current ->
                        if (current is AuthLifecyclePhase.Running && current.token == token) AuthLifecyclePhase.Finished else current
                    }
                    if (updated == AuthLifecyclePhase.Finished) savedState["finished"] = true
                }
                is Result.Failure -> {
                    val needsDiscard = hasConnectedDraft()
                    phase.update { current ->
                        if (current is AuthLifecyclePhase.Running && current.token == token) {
                            AuthLifecyclePhase.Failed(result.error, needsDiscard = needsDiscard)
                        } else {
                            current
                        }
                    }
                }
            }
        } finally {
            cancelLinkJobs()
        }
    }

    fun cancel() {
        val connectedDraft = hasConnectedDraft()
        val previous = phase.getAndUpdate { current ->
            when (current) {
                is AuthLifecyclePhase.Running, is AuthLifecyclePhase.Failed -> AuthLifecyclePhase.Cancelling
                AuthLifecyclePhase.Cancelling, AuthLifecyclePhase.Cancelled, AuthLifecyclePhase.Finished -> current
            }
        }
        val initialNeedsDiscard = when (previous) {
            is AuthLifecyclePhase.Running -> draftId != null && (previous.signInStarted || connectedDraft)
            is AuthLifecyclePhase.Failed -> draftId != null && (previous.needsDiscard || connectedDraft)
            AuthLifecyclePhase.Cancelling, AuthLifecyclePhase.Cancelled, AuthLifecyclePhase.Finished -> return
        }
        cancelLinkJobs()
        var launched = false
        try {
            viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
                launched = true
                var settled = false
                var shouldDiscard = initialNeedsDiscard
                try {
                    signInJob?.cancelAndJoin()
                    shouldDiscard = draftId != null && (initialNeedsDiscard || hasConnectedDraft())
                    val discardTarget = draftId?.takeIf { shouldDiscard }
                    val discarded = if (discardTarget == null) {
                        Result.Success(Unit)
                    } else {
                        captureResult({ it.message.orEmpty() }) { session.discardProvider(discardTarget) }.flatMap { it }
                    }
                    currentCoroutineContext().ensureActive()
                    settled = true
                    when (discarded) {
                        is Result.Success -> {
                            savedState["cancelled"] = true
                            phase.value = AuthLifecyclePhase.Cancelled
                        }
                        is Result.Failure -> phase.value = AuthLifecyclePhase.Failed(
                            error = discarded.error.takeIf(String::isNotBlank)?.let(UiText::Literal)
                                ?: UiText.Resource(R.string.provider_auth_failed),
                            needsDiscard = true,
                        )
                    }
                } finally {
                    if (!settled) failCancelling(shouldDiscard)
                }
            }
        } finally {
            if (!launched) failCancelling(initialNeedsDiscard)
        }
    }

    private fun failCancelling(needsDiscard: Boolean) {
        phase.update { current ->
            if (current == AuthLifecyclePhase.Cancelling) {
                AuthLifecyclePhase.Failed(UiText.Resource(R.string.provider_auth_failed), needsDiscard)
            } else {
                current
            }
        }
    }

    fun respond(answer: String): Result<Unit, String> {
        val token = runningToken() ?: return Result.Success(Unit)
        return authentication.respond(answer, token)
    }

    fun choose(optionId: String): Result<Unit, String> {
        val token = runningToken() ?: return Result.Success(Unit)
        return authentication.choose(optionId, token)
    }

    fun openBrowser() {
        val token = runningToken() ?: return
        val active = ownedActiveAuth(token, authentication.state.value) ?: return
        val url = active.url ?: return
        val copyKey = CopyKey(url, active.userCode)
        val userCode = active.userCode
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            if (userCode != null) performCopy(userCode, R.string.provider_auth_code_copied, copyKey, token)
            performOpenBrowser(url, token)
        }
        val accepted = synchronized(linkJobLock) {
            if (browserJob?.isActive == true || runningToken() != token) false
            else {
                browserJob = job
                true
            }
        }
        if (accepted) job.start() else job.cancel()
    }

    fun copyUrl() {
        val token = runningToken() ?: return
        val active = ownedActiveAuth(token, authentication.state.value) ?: return
        val url = active.url ?: return
        val copyKey = CopyKey(url, active.userCode)
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            performCopy(url, R.string.provider_auth_url_copied, copyKey, token)
        }
        val accepted = synchronized(linkJobLock) {
            if (copyJob?.isActive == true || runningToken() != token) false
            else {
                copyJob = job
                true
            }
        }
        if (accepted) job.start() else job.cancel()
    }

    private suspend fun performOpenBrowser(url: String, token: String) {
        browserGate.withLock {
            if (runningToken() != token) return
            phase.update { current ->
                if (current is AuthLifecyclePhase.Running && current.token == token) current.copy(browserError = null) else current
            }
            val result = captureResult({ UiText.Resource(R.string.provider_auth_open_browser_error) }) {
                browser.openBrowser(url).fold(
                    onSuccess = { Result.Success(it) },
                    onFailure = { Result.Failure(UiText.Literal(it)) },
                )
            }.flatMap { it }
            currentCoroutineContext().ensureActive()
            phase.update { current ->
                if (current !is AuthLifecyclePhase.Running || current.token != token) current
                else when (result) {
                    is Result.Success -> current.copy(browserError = null)
                    is Result.Failure -> current.copy(browserError = ScopedBrowserError(url, result.error))
                }
            }
        }
    }

    private suspend fun performCopy(value: String, @StringRes successRes: Int, key: CopyKey, token: String) {
        copyGate.withLock {
            if (runningToken() != token) return
            val result = captureResult({ it.message.orEmpty() }) { clipboard.copy(value) }.flatMap { it }
            currentCoroutineContext().ensureActive()
            val feedback = when (result) {
                is Result.Success -> ProviderAuthCopyFeedback.Copied(UiText.Resource(successRes))
                is Result.Failure -> ProviderAuthCopyFeedback.Failed(
                    result.error.takeIf(String::isNotBlank)?.let(UiText::Literal)
                        ?: UiText.Resource(R.string.provider_auth_failed),
                )
            }
            phase.update { current ->
                if (current is AuthLifecyclePhase.Running && current.token == token) {
                    current.copy(copyFeedback = ScopedCopyFeedback(key, feedback))
                } else {
                    current
                }
            }
        }
    }
}
