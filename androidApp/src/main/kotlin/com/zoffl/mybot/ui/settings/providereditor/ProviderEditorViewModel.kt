package com.zoffl.mybot.ui.settings.providereditor

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.R
import com.zoffl.mybot.gateway.settings.AuthInputKind
import com.zoffl.mybot.gateway.settings.AuthPrompt
import com.zoffl.mybot.gateway.settings.ProviderMethod
import com.zoffl.mybot.stateful.settings.PreparedAuthAnswer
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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch

private sealed interface EditorPhase {
    data object Loading : EditorPhase
    data class Loaded(
        val loadError: UiText? = null,
        val preparedKeyPrompt: AuthPrompt? = null,
        val keyPreviewError: UiText? = null,
        val selectedMethodId: String? = null,
        val selectedAsDefault: Boolean = false,
        val connectingToken: String? = null,
        val activity: ProviderEditorActivity = ProviderEditorActivity.Idle,
        val error: UiText? = null,
        val needsDiscard: Boolean = false,
    ) : EditorPhase
    data object DiscardingUnloaded : EditorPhase
    data object Saved : EditorPhase
    data object Discarded : EditorPhase
}

private fun ownedActiveAuth(token: String?, auth: ProviderAuthState): ProviderAuthState.Active? =
    if (token != null && auth is ProviderAuthState.Active && auth.sessionToken == token) auth else null

private fun projectLoadedEditorState(
    providerId: String,
    draftId: String,
    source: ProviderState,
    auth: ProviderAuthState,
    loaded: EditorPhase.Loaded,
): ProviderEditorUiState {
    val catalog = source.catalog()
    val provider = findProvider(catalog, providerId)
    if (catalog == null || provider == null || provider.methods.isEmpty()) {
        return ProviderEditorUiState.Unavailable(
            error = loaded.error ?: loaded.loadError ?: UiText.Resource(R.string.providers_dialog_setup_unavailable),
            activity = loaded.activity,
        )
    }
    val options = buildProviderMethodOptions(provider.methods, loaded.selectedMethodId)
    val selectedOption = options.first { it.selected }
    val draftConnected = catalog.connectedDraftId == draftId
    val defaultRequirement = resolveDefaultRequirement(catalog, providerId)
    val useAsDefault = defaultRequirement != ProviderDefaultRequirement.Optional || loaded.selectedAsDefault
    val apiKeySelected = selectedOption.id == "api_key"
    val activeAuth = ownedActiveAuth(loaded.connectingToken, auth)
    val promptError = if (apiKeySelected) activeAuth?.activePrompt?.error?.let(UiText::Literal) else null
    return ProviderEditorUiState.Ready(
        draftId = draftId,
        providerName = provider.name,
        configured = provider.configured,
        methods = options,
        selectedMethod = selectedOption,
        draftConnected = draftConnected,
        defaultRequirement = defaultRequirement,
        useAsDefault = useAsDefault,
        keyPrompt = resolveProviderKeyPrompt(
            apiKeySelected = apiKeySelected,
            draftConnected = draftConnected,
            connectingToken = loaded.connectingToken,
            preparedKeyPrompt = loaded.preparedKeyPrompt,
            keyPreviewError = loaded.keyPreviewError,
            activeAuth = activeAuth,
        ),
        error = promptError ?: loaded.error,
        activity = loaded.activity,
    )
}

private fun projectEditorState(
    providerId: String,
    draftId: String,
    source: ProviderState,
    auth: ProviderAuthState,
    phase: EditorPhase,
): ProviderEditorUiState = when (phase) {
    EditorPhase.Loading -> ProviderEditorUiState.Loading
    EditorPhase.DiscardingUnloaded -> ProviderEditorUiState.Discarding
    EditorPhase.Saved -> ProviderEditorUiState.Saved
    EditorPhase.Discarded -> ProviderEditorUiState.Discarded
    is EditorPhase.Loaded -> projectLoadedEditorState(providerId, draftId, source, auth, phase)
}

@OptIn(ExperimentalForInheritanceCoroutinesApi::class)
private class DerivedProviderEditorStateFlow(
    private val providerId: String,
    private val draftId: String,
    private val providerState: StateFlow<ProviderState>,
    private val authState: StateFlow<ProviderAuthState>,
    private val phaseState: StateFlow<EditorPhase>,
) : StateFlow<ProviderEditorUiState> {
    override val value: ProviderEditorUiState
        get() = projectEditorState(providerId, draftId, providerState.value, authState.value, phaseState.value)

    override val replayCache: List<ProviderEditorUiState>
        get() = listOf(value)

    override suspend fun collect(collector: FlowCollector<ProviderEditorUiState>): Nothing {
        combine(providerState, authState, phaseState) { source, auth, phase ->
            projectEditorState(providerId, draftId, source, auth, phase)
        }.distinctUntilChanged().collect(collector)
        awaitCancellation()
    }
}

private fun findInteractiveApiKeyMethod(methods: List<ProviderMethod>): ProviderMethod? =
    methods.firstOrNull { it.id == "api_key" && it.interactive }

private fun initialEditorPhase(savedState: SavedStateHandle): EditorPhase = when {
    savedState.get<Boolean>("saved") == true -> EditorPhase.Saved
    savedState.get<Boolean>("discarded") == true -> EditorPhase.Discarded
    else -> EditorPhase.Loading
}

private fun authErrorText(message: String?): UiText =
    message?.takeIf(String::isNotBlank)?.let(UiText::Literal) ?: UiText.Resource(R.string.provider_auth_failed)

class ProviderEditorViewModel(
    private val session: ProviderModelsClient,
    private val authentication: ProviderAuthentication,
    private val savedState: SavedStateHandle,
) : ViewModel() {
    private val providerId = savedState.get<String>("provider")!!
    private val draftId = savedState.get<String>("draft-id") ?: UUID.randomUUID().toString().also { savedState["draft-id"] = it }
    private val jobLock = Any()
    private var connectJob: Job? = null

    private val phase = MutableStateFlow(initialEditorPhase(savedState))
    val state: StateFlow<ProviderEditorUiState> = DerivedProviderEditorStateFlow(
        providerId, draftId, session.state, authentication.state, phase,
    )
    private val loadJob: Job? = if (phase.value == EditorPhase.Loading) viewModelScope.launch { loadInitialState() } else null

    private fun isDraftConnected(): Boolean = session.state.value.catalog()?.connectedDraftId == draftId

    private fun currentConnectJob(): Job? = synchronized(jobLock) { connectJob }

    private fun clearConnectingToken(token: String) {
        phase.update { current ->
            if (current is EditorPhase.Loaded && current.connectingToken == token) current.copy(connectingToken = null) else current
        }
    }

    private suspend fun loadInitialState() {
        val selectedMethodId = savedState.get<String>("selected-method")
        val selectedAsDefault = savedState.get<Boolean>("selected-default") == true
        session.load().handleFailure { error ->
            val uiError = error.takeIf(String::isNotBlank)?.let(UiText::Literal) ?: UiText.Resource(R.string.provider_selection_error_load)
            phase.update { current ->
                if (current == EditorPhase.Loading) {
                    EditorPhase.Loaded(loadError = uiError, selectedMethodId = selectedMethodId, selectedAsDefault = selectedAsDefault)
                } else current
            }
            return
        }
        currentCoroutineContext().ensureActive()
        val catalog = session.state.value.catalog()
        val provider = findProvider(catalog, providerId)
        val previewMethod = if (provider != null && catalog?.connectedDraftId != draftId) findInteractiveApiKeyMethod(provider.methods)?.id else null
        val preview = if (previewMethod != null) authentication.previewPrompt(providerId, previewMethod) else Result.Success(null)
        currentCoroutineContext().ensureActive()
        phase.update { current ->
            if (current != EditorPhase.Loading) current
            else EditorPhase.Loaded(
                preparedKeyPrompt = (preview as? Result.Success)?.value,
                keyPreviewError = (preview as? Result.Failure)?.error,
                selectedMethodId = selectedMethodId,
                selectedAsDefault = selectedAsDefault,
            )
        }
    }

    fun selectMethod(methodId: String) {
        val catalog = session.state.value.catalog() ?: return
        val provider = findProvider(catalog, providerId) ?: return
        if (provider.methods.none { it.id == methodId } || catalog.connectedDraftId == draftId) return
        val updated = phase.updateAndGet { current ->
            if (current is EditorPhase.Loaded && current.activity == ProviderEditorActivity.Idle && current.connectingToken == null) {
                current.copy(selectedMethodId = methodId, error = null)
            } else {
                current
            }
        }
        if ((updated as? EditorPhase.Loaded)?.selectedMethodId == methodId) savedState["selected-method"] = methodId
    }

    fun setUseAsDefault(enabled: Boolean) {
        val catalog = session.state.value.catalog() ?: return
        if (resolveDefaultRequirement(catalog, providerId) != ProviderDefaultRequirement.Optional) return
        val updated = phase.updateAndGet { current ->
            if (current is EditorPhase.Loaded && current.activity == ProviderEditorActivity.Idle) {
                current.copy(selectedAsDefault = enabled, error = null)
            } else {
                current
            }
        }
        if ((updated as? EditorPhase.Loaded)?.selectedAsDefault == enabled) savedState["selected-default"] = enabled
    }

    fun clearError() {
        phase.update { current ->
            if (current is EditorPhase.Loaded && current.error != null) current.copy(error = null) else current
        }
    }

    fun submitApiKey(answer: String = "") {
        val ready = state.value as? ProviderEditorUiState.Ready ?: return
        if (ready.activity != ProviderEditorActivity.Idle || ready.draftConnected) return
        if (ready.selectedMethod.id != "api_key" || !ready.selectedMethod.interactive) return
        when (val prompt = ready.keyPrompt) {
            is ProviderKeyPrompt.Active -> {
                if (prompt.submitting || prompt.prompt !is AuthPrompt.Input) return
                if (prompt.prompt.kind == AuthInputKind.Secret && answer.isBlank()) return
                val token = (phase.value as? EditorPhase.Loaded)?.connectingToken ?: return
                clearError()
                authentication.respond(answer, token)
            }
            is ProviderKeyPrompt.Prepared -> {
                if (prompt.prompt !is AuthPrompt.Input) return
                if (prompt.prompt.kind == AuthInputKind.Secret && answer.isBlank()) return
                startConnectApiKey(PreparedAuthAnswer(prompt.prompt, answer))
            }
            ProviderKeyPrompt.Idle, is ProviderKeyPrompt.PreviewFailed -> startConnectApiKey(null)
            ProviderKeyPrompt.Waiting -> Unit
        }
    }

    fun chooseKeyOption(optionId: String) {
        val ready = state.value as? ProviderEditorUiState.Ready ?: return
        if (ready.activity != ProviderEditorActivity.Idle || ready.draftConnected) return
        if (ready.selectedMethod.id != "api_key" || !ready.selectedMethod.interactive) return
        when (val prompt = ready.keyPrompt) {
            is ProviderKeyPrompt.Prepared -> {
                val select = prompt.prompt as? AuthPrompt.Select ?: return
                if (select.options.none { it.id == optionId }) return
                startConnectApiKey(PreparedAuthAnswer(prompt.prompt, optionId))
            }
            is ProviderKeyPrompt.Active -> {
                if (prompt.submitting) return
                val select = prompt.prompt as? AuthPrompt.Select ?: return
                if (select.options.none { it.id == optionId }) return
                val token = (phase.value as? EditorPhase.Loaded)?.connectingToken ?: return
                clearError()
                authentication.choose(optionId, token)
            }
            ProviderKeyPrompt.Idle, ProviderKeyPrompt.Waiting, is ProviderKeyPrompt.PreviewFailed -> Unit
        }
    }

    private fun startConnectApiKey(prepared: PreparedAuthAnswer?) {
        val token = UUID.randomUUID().toString()
        val updated = phase.updateAndGet { current ->
            if (current is EditorPhase.Loaded && current.activity == ProviderEditorActivity.Idle && current.connectingToken == null) {
                current.copy(selectedMethodId = "api_key", connectingToken = token, error = null, keyPreviewError = null)
            } else {
                current
            }
        }
        if ((updated as? EditorPhase.Loaded)?.connectingToken != token) return
        savedState["selected-method"] = "api_key"
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                val result = captureResult({ authErrorText(it.message) }) {
                    authentication.signIn(providerId, "api_key", draftId, prepared, sessionToken = token).fold(
                        onSuccess = { Result.Success(it) },
                        onFailure = { Result.Failure(UiText.Literal(it)) },
                    )
                }.flatMap { it }
                currentCoroutineContext().ensureActive()
                phase.update { current ->
                    if (current !is EditorPhase.Loaded || current.connectingToken != token) current
                    else current.copy(connectingToken = null, error = (result as? Result.Failure)?.error)
                }
            } finally {
                val currentJob = currentCoroutineContext()[Job]
                synchronized(jobLock) { if (connectJob === currentJob) connectJob = null }
                clearConnectingToken(token)
            }
        }
        val accepted = synchronized(jobLock) {
            val current = phase.value
            if (current is EditorPhase.Loaded && current.activity == ProviderEditorActivity.Idle && current.connectingToken == token) {
                connectJob = job
                true
            } else false
        }
        if (!accepted || !job.start()) {
            job.cancel()
            synchronized(jobLock) { if (connectJob === job) connectJob = null }
            clearConnectingToken(token)
        }
    }

    fun save() {
        val ready = state.value as? ProviderEditorUiState.Ready ?: return
        if (ready.activity != ProviderEditorActivity.Idle) return
        val canSave = (ready.selectedMethod.interactive && ready.draftConnected) ||
            (ready.selectedMethod.configured && ready.keyPrompt !is ProviderKeyPrompt.Waiting && ready.keyPrompt !is ProviderKeyPrompt.Active)
        if (!canSave) return
        val saveDraft = ready.draftConnected
        val setDefault = ready.useAsDefault
        val updated = phase.updateAndGet { current ->
            if (current is EditorPhase.Loaded && current.activity == ProviderEditorActivity.Idle && current.connectingToken == null) {
                current.copy(activity = ProviderEditorActivity.Saving, error = null)
            } else {
                current
            }
        }
        if ((updated as? EditorPhase.Loaded)?.activity != ProviderEditorActivity.Saving) return
        var launched = false
        try {
            viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
                launched = true
                var settled = false
                try {
                    val result = performSave(saveDraft, setDefault)
                    currentCoroutineContext().ensureActive()
                    settled = true
                    when (result) {
                        is Result.Success -> {
                            val committed = phase.updateAndGet { current ->
                                if (current is EditorPhase.Loaded && current.activity == ProviderEditorActivity.Saving) EditorPhase.Saved else current
                            }
                            if (committed == EditorPhase.Saved) savedState["saved"] = true
                        }
                        is Result.Failure -> phase.update { current ->
                            if (current is EditorPhase.Loaded && current.activity == ProviderEditorActivity.Saving) {
                                current.copy(activity = ProviderEditorActivity.Idle, error = result.error)
                            } else {
                                current
                            }
                        }
                    }
                } finally {
                    if (!settled) clearSaving()
                }
            }
        } finally {
            if (!launched) clearSaving()
        }
    }

    private suspend fun performSave(saveDraft: Boolean, setDefault: Boolean): Result<Unit, UiText> {
        if (saveDraft) {
            val saved = captureResult({ it.message.orEmpty() }) { session.saveProvider(draftId) }.flatMap { it }
            saved.handleFailure { return Result.Failure(authErrorText(it)) }
        }
        if (setDefault) {
            return captureResult({ authErrorText(it.message) }) { session.selectProviderDefault(providerId) }.flatMap { it }
        }
        return Result.Success(Unit)
    }

    private fun clearSaving() {
        phase.update { current ->
            if (current is EditorPhase.Loaded && current.activity == ProviderEditorActivity.Saving) {
                current.copy(activity = ProviderEditorActivity.Idle)
            } else {
                current
            }
        }
    }

    fun discard() {
        val previous = phase.getAndUpdate { current ->
            when (current) {
                EditorPhase.Loading -> EditorPhase.DiscardingUnloaded
                is EditorPhase.Loaded -> if (current.activity == ProviderEditorActivity.Idle) {
                    current.copy(activity = ProviderEditorActivity.Discarding, connectingToken = null, error = null)
                } else {
                    current
                }
                EditorPhase.DiscardingUnloaded, EditorPhase.Saved, EditorPhase.Discarded -> current
            }
        }
        val hadActiveConnect = when (previous) {
            EditorPhase.Loading -> false
            is EditorPhase.Loaded -> {
                if (previous.activity != ProviderEditorActivity.Idle) return
                previous.connectingToken != null
            }
            EditorPhase.DiscardingUnloaded, EditorPhase.Saved, EditorPhase.Discarded -> return
        }
        val previousNeedsDiscard = (previous as? EditorPhase.Loaded)?.needsDiscard == true
        var launched = false
        try {
            viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
                launched = true
                var settled = false
                var shouldDiscard = hadActiveConnect || previousNeedsDiscard
                try {
                    loadJob?.cancelAndJoin()
                    currentConnectJob()?.cancelAndJoin()
                    shouldDiscard = hadActiveConnect || previousNeedsDiscard || isDraftConnected()
                    val discarded = if (!shouldDiscard) {
                        Result.Success(Unit)
                    } else {
                        captureResult({ it.message.orEmpty() }) { session.discardProvider(draftId) }.flatMap { it }
                    }
                    currentCoroutineContext().ensureActive()
                    settled = true
                    when (discarded) {
                        is Result.Success -> {
                            savedState["discarded"] = true
                            phase.value = EditorPhase.Discarded
                        }
                        is Result.Failure -> failDiscarding(authErrorText(discarded.error), needsDiscard = true)
                    }
                } finally {
                    if (!settled) failDiscarding(UiText.Resource(R.string.provider_auth_failed), shouldDiscard)
                }
            }
        } finally {
            if (!launched) failDiscarding(UiText.Resource(R.string.provider_auth_failed), hadActiveConnect || previousNeedsDiscard)
        }
    }

    private fun failDiscarding(error: UiText, needsDiscard: Boolean) {
        val selectedMethodId = savedState.get<String>("selected-method")
        val selectedAsDefault = savedState.get<Boolean>("selected-default") == true
        phase.update { current ->
            when (current) {
                is EditorPhase.Loaded -> if (current.activity == ProviderEditorActivity.Discarding) {
                    current.copy(
                        activity = ProviderEditorActivity.Idle,
                        connectingToken = null,
                        error = error,
                        needsDiscard = needsDiscard,
                    )
                } else {
                    current
                }
                EditorPhase.DiscardingUnloaded -> EditorPhase.Loaded(
                    selectedMethodId = selectedMethodId,
                    selectedAsDefault = selectedAsDefault,
                    error = error,
                    needsDiscard = needsDiscard,
                )
                else -> current
            }
        }
    }
}
