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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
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

private sealed interface EditorPhase {
    data class Loading(
        val selectedMethodId: String? = null,
        val selectedAsDefault: Boolean = false,
    ) : EditorPhase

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

    data class DiscardingUnloaded(
        val selectedMethodId: String? = null,
        val selectedAsDefault: Boolean = false,
    ) : EditorPhase

    data object Saved : EditorPhase
    data object Discarded : EditorPhase
}

private data class EditorInternals(
    val providerState: ProviderState,
    val authState: ProviderAuthState,
    val phase: EditorPhase,
)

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
        useAsDefault = defaultRequirement != ProviderDefaultRequirement.Optional || loaded.selectedAsDefault,
        keyPrompt = resolveProviderKeyPrompt(apiKeySelected, draftConnected, loaded.connectingToken, loaded.preparedKeyPrompt, loaded.keyPreviewError, activeAuth),
        error = promptError ?: loaded.error,
        activity = loaded.activity,
    )
}

private fun projectEditorState(providerId: String, draftId: String, internals: EditorInternals): ProviderEditorUiState =
    when (val phase = internals.phase) {
        is EditorPhase.Loading -> ProviderEditorUiState.Loading
        is EditorPhase.DiscardingUnloaded -> ProviderEditorUiState.Discarding
        EditorPhase.Saved -> ProviderEditorUiState.Saved
        EditorPhase.Discarded -> ProviderEditorUiState.Discarded
        is EditorPhase.Loaded -> projectLoadedEditorState(providerId, draftId, internals.providerState, internals.authState, phase)
    }

private fun findInteractiveApiKeyMethod(methods: List<ProviderMethod>): ProviderMethod? =
    methods.firstOrNull { it.id == "api_key" && it.interactive }

private fun initialEditorPhase(savedState: SavedStateHandle): EditorPhase = when {
    savedState.get<Boolean>("saved") == true -> EditorPhase.Saved
    savedState.get<Boolean>("discarded") == true -> EditorPhase.Discarded
    else -> EditorPhase.Loading(
        selectedMethodId = savedState.get<String>("selected-method"),
        selectedAsDefault = savedState.get<Boolean>("selected-default") == true,
    )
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
    private var loadJob: Job? = null
    private var connectJob: Job? = null

    private val internals = MutableStateFlow(
        EditorInternals(
            providerState = session.state.value,
            authState = authentication.state.value,
            phase = initialEditorPhase(savedState),
        ),
    )
    val state: StateFlow<ProviderEditorUiState> = internals
        .map { projectEditorState(providerId, draftId, it) }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, projectEditorState(providerId, draftId, internals.value))

    init {
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            combine(session.state, authentication.state, ::Pair).collect { (providerState, authState) ->
                internals.update { it.copy(providerState = providerState, authState = authState) }
            }
        }
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            internals.map { it.phase }.distinctUntilChanged().collect { phase ->
                when (phase) {
                    is EditorPhase.Loaded -> {
                        phase.selectedMethodId?.let { savedState["selected-method"] = it }
                        savedState["selected-default"] = phase.selectedAsDefault
                    }
                    EditorPhase.Saved -> savedState["saved"] = true
                    EditorPhase.Discarded -> savedState["discarded"] = true
                    is EditorPhase.Loading, is EditorPhase.DiscardingUnloaded -> Unit
                }
            }
        }
        if (internals.value.phase is EditorPhase.Loading) {
            loadJob = viewModelScope.launch { loadInitialState() }
        }
    }

    private fun isDraftConnected(): Boolean = internals.value.providerState.catalog()?.connectedDraftId == draftId

    private fun currentConnectJob(): Job? = synchronized(jobLock) { connectJob }

    private fun clearConnectingToken(token: String) {
        updatePhase { current ->
            if (current is EditorPhase.Loaded && current.connectingToken == token) current.copy(connectingToken = null) else current
        }
    }

    private suspend fun loadInitialState() {
        val loadResult = captureResult({ it.message.orEmpty() }) { session.load() }.flatMap { it }
        loadResult.handleFailure { error ->
            val uiError = error.takeIf(String::isNotBlank)?.let(UiText::Literal) ?: UiText.Resource(R.string.provider_selection_error_load)
            updatePhase { current ->
                if (current is EditorPhase.Loading) {
                    EditorPhase.Loaded(
                        loadError = uiError,
                        selectedMethodId = current.selectedMethodId,
                        selectedAsDefault = current.selectedAsDefault,
                    )
                } else {
                    current
                }
            }
            return
        }
        currentCoroutineContext().ensureActive()
        val catalog = internals.value.providerState.catalog()
        val provider = findProvider(catalog, providerId)
        val previewMethod = if (provider != null && catalog?.connectedDraftId != draftId) findInteractiveApiKeyMethod(provider.methods)?.id else null
        val preview = if (previewMethod != null) {
            captureResult({ authErrorText(it.message) }) { authentication.previewPrompt(providerId, previewMethod) }.flatMap { it }
        } else {
            Result.Success(null)
        }
        currentCoroutineContext().ensureActive()
        updatePhase { current ->
            if (current !is EditorPhase.Loading) current
            else EditorPhase.Loaded(
                preparedKeyPrompt = (preview as? Result.Success)?.value,
                keyPreviewError = (preview as? Result.Failure)?.error,
                selectedMethodId = current.selectedMethodId,
                selectedAsDefault = current.selectedAsDefault,
            )
        }
    }

    fun selectMethod(methodId: String) {
        internals.update { current ->
            val catalog = current.providerState.catalog() ?: return@update current
            val provider = findProvider(catalog, providerId) ?: return@update current
            if (provider.methods.none { it.id == methodId } || catalog.connectedDraftId == draftId) return@update current
            val phase = current.phase as? EditorPhase.Loaded ?: return@update current
            if (phase.activity != ProviderEditorActivity.Idle || phase.connectingToken != null) return@update current
            current.copy(phase = phase.copy(selectedMethodId = methodId, error = null))
        }
    }

    fun setUseAsDefault(enabled: Boolean) {
        internals.update { current ->
            val catalog = current.providerState.catalog() ?: return@update current
            if (resolveDefaultRequirement(catalog, providerId) != ProviderDefaultRequirement.Optional) return@update current
            val phase = current.phase as? EditorPhase.Loaded ?: return@update current
            if (phase.activity != ProviderEditorActivity.Idle) return@update current
            current.copy(phase = phase.copy(selectedAsDefault = enabled, error = null))
        }
    }

    fun clearError() {
        updatePhase { current ->
            if (current is EditorPhase.Loaded && current.error != null) current.copy(error = null) else current
        }
    }

    fun submitApiKey(answer: String = "") {
        val snapshot = internals.value
        val ready = projectEditorState(providerId, draftId, snapshot) as? ProviderEditorUiState.Ready ?: return
        if (ready.activity != ProviderEditorActivity.Idle || ready.draftConnected) return
        if (ready.selectedMethod.id != "api_key" || !ready.selectedMethod.interactive) return
        when (val prompt = ready.keyPrompt) {
            is ProviderKeyPrompt.Active -> {
                if (prompt.submitting || prompt.prompt !is AuthPrompt.Input) return
                if (prompt.prompt.kind == AuthInputKind.Secret && answer.isBlank()) return
                val token = (snapshot.phase as? EditorPhase.Loaded)?.connectingToken ?: return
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
        val snapshot = internals.value
        val ready = projectEditorState(providerId, draftId, snapshot) as? ProviderEditorUiState.Ready ?: return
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
                val token = (snapshot.phase as? EditorPhase.Loaded)?.connectingToken ?: return
                clearError()
                authentication.choose(optionId, token)
            }
            ProviderKeyPrompt.Idle, ProviderKeyPrompt.Waiting, is ProviderKeyPrompt.PreviewFailed -> Unit
        }
    }

    private fun startConnectApiKey(prepared: PreparedAuthAnswer?) {
        val token = UUID.randomUUID().toString()
        val updated = updatePhaseAndGet { current ->
            if (current is EditorPhase.Loaded && current.activity == ProviderEditorActivity.Idle && current.connectingToken == null) {
                current.copy(selectedMethodId = "api_key", connectingToken = token, error = null, keyPreviewError = null)
            } else {
                current
            }
        }
        if ((updated as? EditorPhase.Loaded)?.connectingToken != token) return
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                val result = captureResult({ authErrorText(it.message) }) {
                    authentication.signIn(providerId, "api_key", draftId, prepared, sessionToken = token).fold(
                        onSuccess = { Result.Success(it) },
                        onFailure = { Result.Failure(UiText.Literal(it)) },
                    )
                }.flatMap { it }
                currentCoroutineContext().ensureActive()
                updatePhase { current ->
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
            val current = internals.value.phase
            if (current is EditorPhase.Loaded && current.activity == ProviderEditorActivity.Idle && current.connectingToken == token) {
                connectJob = job
                true
            } else {
                false
            }
        }
        if (!accepted || !job.start()) {
            job.cancel()
            synchronized(jobLock) { if (connectJob === job) connectJob = null }
            clearConnectingToken(token)
        }
    }

    private fun canSaveReady(ready: ProviderEditorUiState.Ready, connectingToken: String?): Boolean =
        ready.activity == ProviderEditorActivity.Idle && connectingToken == null && (
            (ready.selectedMethod.interactive && ready.draftConnected) ||
                (ready.selectedMethod.configured && ready.keyPrompt !is ProviderKeyPrompt.Waiting && ready.keyPrompt !is ProviderKeyPrompt.Active)
            )

    fun save() {
        val previous = internals.getAndUpdate { current ->
            val ready = projectEditorState(providerId, draftId, current) as? ProviderEditorUiState.Ready ?: return@getAndUpdate current
            val phase = current.phase as? EditorPhase.Loaded ?: return@getAndUpdate current
            if (canSaveReady(ready, phase.connectingToken)) {
                current.copy(phase = phase.copy(activity = ProviderEditorActivity.Saving, error = null))
            } else current
        }
        val ready = projectEditorState(providerId, draftId, previous) as? ProviderEditorUiState.Ready ?: return
        val phase = previous.phase as? EditorPhase.Loaded ?: return
        if (!canSaveReady(ready, phase.connectingToken)) return
        val saveDraft = ready.draftConnected
        val setDefault = ready.useAsDefault
        var launched = false
        try {
            viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
                launched = true
                var settled = false
                try {
                    val result = performSave(saveDraft, setDefault)
                    currentCoroutineContext().ensureActive()
                    settled = true
                    updatePhase { current ->
                        if (current !is EditorPhase.Loaded || current.activity != ProviderEditorActivity.Saving) current
                        else when (result) {
                            is Result.Success -> EditorPhase.Saved
                            is Result.Failure -> current.copy(activity = ProviderEditorActivity.Idle, error = result.error)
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
        updatePhase { current ->
            if (current is EditorPhase.Loaded && current.activity == ProviderEditorActivity.Saving) {
                current.copy(activity = ProviderEditorActivity.Idle)
            } else {
                current
            }
        }
    }

    fun discard() {
        val previous = internals.getAndUpdate { current ->
            val next = when (val p = current.phase) {
                is EditorPhase.Loading -> EditorPhase.DiscardingUnloaded(p.selectedMethodId, p.selectedAsDefault)
                is EditorPhase.Loaded -> if (p.activity == ProviderEditorActivity.Idle) {
                    p.copy(activity = ProviderEditorActivity.Discarding, connectingToken = null, error = null)
                } else p
                is EditorPhase.DiscardingUnloaded, EditorPhase.Saved, EditorPhase.Discarded -> p
            }
            current.copy(phase = next)
        }.phase
        val hadActiveConnect = when (previous) {
            is EditorPhase.Loading -> false
            is EditorPhase.Loaded -> if (previous.activity != ProviderEditorActivity.Idle) return else previous.connectingToken != null
            is EditorPhase.DiscardingUnloaded, EditorPhase.Saved, EditorPhase.Discarded -> return
        }
        val previousNeedsDiscard = (previous as? EditorPhase.Loaded)?.needsDiscard == true
        var launched = false
        try {
            viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
                launched = true
                var settled = false
                var cancelled = false
                var shouldDiscard = hadActiveConnect || previousNeedsDiscard
                try {
                    loadJob?.cancelAndJoin()
                    currentConnectJob()?.cancelAndJoin()
                    shouldDiscard = hadActiveConnect || previousNeedsDiscard || isDraftConnected()
                    val discarded = if (!shouldDiscard) Result.Success(Unit)
                    else captureResult({ it.message.orEmpty() }) { session.discardProvider(draftId) }.flatMap { it }
                    currentCoroutineContext().ensureActive()
                    settled = true
                    when (discarded) {
                        is Result.Success -> updatePhase { current ->
                            if (current is EditorPhase.DiscardingUnloaded || (current is EditorPhase.Loaded && current.activity == ProviderEditorActivity.Discarding)) {
                                EditorPhase.Discarded
                            } else current
                        }
                        is Result.Failure -> failDiscarding(authErrorText(discarded.error), needsDiscard = true)
                    }
                } catch (error: CancellationException) {
                    cancelled = true
                    throw error
                } finally {
                    if (!settled) failDiscarding(if (cancelled) null else UiText.Resource(R.string.provider_auth_failed), shouldDiscard)
                }
            }
        } finally {
            if (!launched) failDiscarding(UiText.Resource(R.string.provider_auth_failed), hadActiveConnect || previousNeedsDiscard)
        }
    }

    private fun failDiscarding(error: UiText?, needsDiscard: Boolean) {
        updatePhase { current ->
            when (current) {
                is EditorPhase.Loaded -> if (current.activity == ProviderEditorActivity.Discarding) {
                    current.copy(activity = ProviderEditorActivity.Idle, connectingToken = null, error = error, needsDiscard = needsDiscard)
                } else {
                    current
                }
                is EditorPhase.DiscardingUnloaded -> EditorPhase.Loaded(
                    selectedMethodId = current.selectedMethodId,
                    selectedAsDefault = current.selectedAsDefault,
                    error = error,
                    needsDiscard = needsDiscard,
                )
                else -> current
            }
        }
    }

    private fun updatePhase(transform: (EditorPhase) -> EditorPhase) {
        internals.update { current -> current.copy(phase = transform(current.phase)) }
    }

    private fun updatePhaseAndGet(transform: (EditorPhase) -> EditorPhase): EditorPhase =
        internals.updateAndGet { current -> current.copy(phase = transform(current.phase)) }.phase
}
