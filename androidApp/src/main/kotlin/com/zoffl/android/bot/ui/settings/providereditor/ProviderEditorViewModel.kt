package com.zoffl.android.bot.ui.settings.providereditor

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.android.bot.R
import com.zoffl.android.bot.analytics.AppAnalytics
import com.zoffl.android.bot.analytics.ModelSelected
import com.zoffl.android.bot.analytics.SetupAppEvent
import com.zoffl.android.bot.gateway.settings.AuthPrompt
import com.zoffl.android.bot.gateway.settings.ModelRef
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.stateful.settings.PreparedAuthAnswer
import com.zoffl.android.bot.stateful.settings.ProviderAuthentication
import com.zoffl.android.bot.stateful.settings.ProviderModelsClient
import com.zoffl.android.bot.stateful.settings.catalog
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.UiText
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.flatMap
import com.zoffl.android.bot.util.fold
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.log
import java.util.UUID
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

class ProviderEditorViewModel(
    private val session: ProviderModelsClient,
    private val authentication: ProviderAuthentication,
    private val savedState: SavedStateHandle,
    private val analytics: AppAnalytics,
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
            combine(session.state, authentication.state, ::Pair).collect { [providerState, authState] ->
                internals.update { it.copy(providerState = providerState, authState = authState) }
            }
        }
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            internals.map { it.phase }.distinctUntilChanged().collect(::persistPhase)
        }
        if (internals.value.phase is EditorPhase.Loading) {
            loadJob = viewModelScope.launch { loadInitialState() }
        }
    }

    private fun persistPhase(phase: EditorPhase) {
        when (phase) {
            is EditorPhase.Loaded -> persistLoadedPhase(phase)
            EditorPhase.Saved -> savedState["saved"] = true
            EditorPhase.Discarded -> savedState["discarded"] = true
            is EditorPhase.Loading, is EditorPhase.DiscardingUnloaded -> Unit
        }
    }

    private fun persistLoadedPhase(phase: EditorPhase.Loaded) {
        if (phase.selectedMethodId != null) savedState["selected-method"] = phase.selectedMethodId
        savedState["selected-default"] = phase.selectedAsDefault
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
            recordInitialLoadError(loadErrorText(error))
            return
        }
        currentCoroutineContext().ensureActive()
        val preview = previewApiKeyIfNeeded()
        currentCoroutineContext().ensureActive()
        finishInitialLoad(preview)
    }

    private fun recordInitialLoadError(uiError: UiText) {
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
    }

    private suspend fun previewApiKeyIfNeeded(): Result<AuthPrompt?, UiText> {
        val catalog = internals.value.providerState.catalog()
        if (!shouldPreviewApiKey(catalog)) return Result.Success(null)
        return captureResult({ authErrorText(it.message) }) {
            authentication.previewPrompt(providerId, "api_key")
        }.flatMap { it }
    }

    private fun shouldPreviewApiKey(catalog: ProviderCatalog?): Boolean =
        catalog != null && catalog.connectedDraftId != draftId && hasInteractiveApiKeyMethod(findProvider(catalog, providerId))

    private fun finishInitialLoad(preview: Result<AuthPrompt?, UiText>) {
        val prepared = if (preview is Result.Success) preview.value else null
        val error = if (preview is Result.Failure) preview.error else null
        updatePhase { current ->
            if (current is EditorPhase.Loading) {
                EditorPhase.Loaded(
                    preparedKeyPrompt = prepared,
                    keyPreviewError = error,
                    selectedMethodId = current.selectedMethodId,
                    selectedAsDefault = current.selectedAsDefault,
                )
            } else {
                current
            }
        }
    }

    fun selectMethod(methodId: String) {
        internals.update { current ->
            val phase = selectableMethodPhase(current, methodId) ?: return@update current
            current.copy(phase = phase.copy(selectedMethodId = methodId, error = null))
        }
    }

    private fun selectableMethodPhase(current: EditorInternals, methodId: String): EditorPhase.Loaded? {
        val catalog = current.providerState.catalog() ?: return null
        if (!hasSelectableMethod(catalog, methodId)) return null
        return idleUnconnectedPhase(current.phase)
    }

    private fun hasSelectableMethod(catalog: ProviderCatalog, methodId: String): Boolean {
        if (catalog.connectedDraftId == draftId) return false
        val provider = findProvider(catalog, providerId) ?: return false
        return provider.methods.any { it.id == methodId }
    }

    fun setUseAsDefault(enabled: Boolean) {
        internals.update { current ->
            val phase = optionalDefaultPhase(current) ?: return@update current
            current.copy(phase = phase.copy(selectedAsDefault = enabled, error = null))
        }
    }

    private fun optionalDefaultPhase(current: EditorInternals): EditorPhase.Loaded? {
        if (!isOptionalDefault(current)) return null
        return idleLoadedPhase(current.phase)
    }

    private fun isOptionalDefault(current: EditorInternals): Boolean {
        val catalog = current.providerState.catalog() ?: return false
        return resolveDefaultRequirement(catalog, providerId) == ProviderDefaultRequirement.Optional
    }

    fun clearError() {
        updatePhase { current ->
            if (current is EditorPhase.Loaded && current.error != null) current.copy(error = null) else current
        }
    }

    fun submitApiKey(answer: String = "") {
        val snapshot = internals.value
        val ready = readyApiKeyEditor(snapshot) ?: return
        handleApiKeySubmission(snapshot, ready.keyPrompt, answer)
    }

    private fun handleApiKeySubmission(snapshot: EditorInternals, prompt: ProviderKeyPrompt, answer: String) {
        when (prompt) {
            is ProviderKeyPrompt.Active -> submitActiveApiKey(snapshot, prompt, answer)
            is ProviderKeyPrompt.Prepared -> submitPreparedApiKey(prompt, answer)
            else -> startConnectIfPromptIdle(prompt)
        }
    }

    private fun startConnectIfPromptIdle(prompt: ProviderKeyPrompt) {
        if (prompt is ProviderKeyPrompt.Idle || prompt is ProviderKeyPrompt.PreviewFailed) {
            startConnectApiKey(null)
        }
    }

    private fun readyApiKeyEditor(snapshot: EditorInternals): ProviderEditorUiState.Ready? {
        val ready = projectEditorState(providerId, draftId, snapshot) as? ProviderEditorUiState.Ready ?: return null
        return ready.takeIf(::isReadyForApiKeyEntry)
    }

    private fun submitActiveApiKey(snapshot: EditorInternals, prompt: ProviderKeyPrompt.Active, answer: String) {
        if (!canSubmitActiveInput(prompt, answer)) return
        val token = connectingTokenOf(snapshot.phase) ?: return
        clearError()
        authentication.respond(answer, token)
    }

    private fun submitPreparedApiKey(prompt: ProviderKeyPrompt.Prepared, answer: String) {
        val input = prompt.prompt as? AuthPrompt.Input ?: return
        if (isBlankSecretAnswer(input, answer)) return
        startConnectApiKey(PreparedAuthAnswer(input, answer))
    }

    fun chooseKeyOption(optionId: String) {
        val snapshot = internals.value
        val ready = readyApiKeyEditor(snapshot) ?: return
        handleKeyOptionChoice(snapshot, ready.keyPrompt, optionId)
    }

    private fun handleKeyOptionChoice(snapshot: EditorInternals, prompt: ProviderKeyPrompt, optionId: String) {
        when (prompt) {
            is ProviderKeyPrompt.Prepared -> choosePreparedKeyOption(prompt, optionId)
            is ProviderKeyPrompt.Active -> chooseActiveKeyOption(snapshot, prompt, optionId)
            else -> Unit
        }
    }

    private fun choosePreparedKeyOption(prompt: ProviderKeyPrompt.Prepared, optionId: String) {
        val select = prompt.prompt as? AuthPrompt.Select ?: return
        if (!containsSelectOption(select, optionId)) return
        startConnectApiKey(PreparedAuthAnswer(select, optionId))
    }

    private fun chooseActiveKeyOption(snapshot: EditorInternals, prompt: ProviderKeyPrompt.Active, optionId: String) {
        if (!canChooseActiveOption(prompt, optionId)) return
        val token = connectingTokenOf(snapshot.phase) ?: return
        clearError()
        authentication.choose(optionId, token)
    }

    private fun startConnectApiKey(prepared: PreparedAuthAnswer?) {
        val token = claimConnectToken() ?: return
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            executeConnectApiKey(token, prepared)
        }
        if (!registerConnectJob(token, job) || !job.start()) {
            abortConnectJob(token, job)
        }
    }

    private fun claimConnectToken(): String? {
        val token = UUID.randomUUID().toString()
        val updated = updatePhaseAndGet { current ->
            if (idleUnconnectedPhase(current) != null) {
                (current as EditorPhase.Loaded).copy(selectedMethodId = "api_key", connectingToken = token, error = null, keyPreviewError = null)
            } else {
                current
            }
        }
        return token.takeIf { connectingTokenOf(updated) == token }
    }

    private suspend fun executeConnectApiKey(token: String, prepared: PreparedAuthAnswer?) {
        try {
            val result = runApiKeySignIn(token, prepared)
            currentCoroutineContext().ensureActive()
            applyConnectResult(token, result)
        } finally {
            clearConnectJob(currentCoroutineContext()[Job])
            clearConnectingToken(token)
        }
    }

    private suspend fun runApiKeySignIn(token: String, prepared: PreparedAuthAnswer?): Result<Unit, UiText> =
        captureResult({ authErrorText(it.message) }) {
            authentication.signIn(providerId, "api_key", draftId, prepared, sessionToken = token).fold(
                onSuccess = { Result.Success(it) },
                onFailure = { Result.Failure(UiText.Literal(it)) },
            )
        }.flatMap { it }

    private fun applyConnectResult(token: String, result: Result<Unit, UiText>) {
        val error = if (result is Result.Failure) result.error else null
        updatePhase { current ->
            if (current is EditorPhase.Loaded && current.connectingToken == token) {
                current.copy(connectingToken = null, error = error)
            } else {
                current
            }
        }
    }

    private fun registerConnectJob(token: String, job: Job): Boolean = synchronized(jobLock) {
        val current = internals.value.phase
        if (current is EditorPhase.Loaded && current.activity == ProviderEditorActivity.Idle && current.connectingToken == token) {
            connectJob = job
            true
        } else {
            false
        }
    }

    private fun clearConnectJob(job: Job?) {
        synchronized(jobLock) { if (connectJob === job) connectJob = null }
    }

    private fun abortConnectJob(token: String, job: Job) {
        job.cancel()
        clearConnectJob(job)
        clearConnectingToken(token)
    }

    fun save() {
        val ready = claimSave() ?: return
        var launched = false
        try {
            viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
                launched = true
                runSaveTask(ready.draftConnected, ready.useAsDefault)
            }
        } finally {
            if (!launched) clearSaving()
        }
    }

    private fun claimSave(): ProviderEditorUiState.Ready? {
        val previous = internals.getAndUpdate(::markSavingIfReady)
        return savableReadyState(previous)
    }

    private fun markSavingIfReady(current: EditorInternals): EditorInternals {
        if (savableReadyState(current) == null) return current
        val phase = current.phase as EditorPhase.Loaded
        return current.copy(phase = phase.copy(activity = ProviderEditorActivity.Saving, error = null))
    }

    private fun savableReadyState(current: EditorInternals): ProviderEditorUiState.Ready? {
        val ready = projectEditorState(providerId, draftId, current) as? ProviderEditorUiState.Ready ?: return null
        return ready.takeIf { isSavableLoadedPhase(it, current.phase) }
    }

    private suspend fun runSaveTask(saveDraft: Boolean, setDefault: Boolean) {
        var settled = false
        try {
            val result = performSave(saveDraft, setDefault)
            currentCoroutineContext().ensureActive()
            settled = true
            applySaveResult(result)
        } finally {
            if (!settled) clearSaving()
        }
    }

    private fun applySaveResult(result: Result<Unit, UiText>) {
        updatePhase { current ->
            if (!isSavingPhase(current)) current
            else when (result) {
                is Result.Success -> EditorPhase.Saved
                is Result.Failure -> (current as EditorPhase.Loaded).copy(activity = ProviderEditorActivity.Idle, error = result.error)
            }
        }
    }

    private suspend fun performSave(saveDraft: Boolean, setDefault: Boolean): Result<Unit, UiText> {
        if (saveDraft) {
            val saved = captureResult({ it.message.orEmpty() }) { session.saveProvider(draftId) }.flatMap { it }
            saved.handleFailure { return Result.Failure(authErrorText(it)) }
        }
        if (setDefault) return selectDefaultProvider()
        return Result.Success(Unit)
    }

    private suspend fun selectDefaultProvider(): Result<Unit, UiText> {
        val completingSetup = session.state.value !is Readiness.Ready
        val result = captureResult({ authErrorText(it.message) }) { session.selectProviderDefault(providerId) }.flatMap { it }
        if (result is Result.Success) logSelectedProviderModel(completingSetup)
        return result
    }

    private suspend fun logSelectedProviderModel(completingSetup: Boolean) {
        analytics.log(selectedModelEvent(session.state.value.catalog()?.defaultModel)).handleFailure { log { it } }
        if (completingSetup) analytics.log(SetupAppEvent.ModelSetupCompleted).handleFailure { log { it } }
    }

    private fun selectedModelEvent(selected: ModelRef?): ModelSelected =
        if (selected != null) ModelSelected(selected.provider, selected.modelId) else ModelSelected(providerId)

    private fun clearSaving() {
        updatePhase { current ->
            if (isSavingPhase(current)) (current as EditorPhase.Loaded).copy(activity = ProviderEditorActivity.Idle) else current
        }
    }

    fun discard() {
        val initialNeedsDiscard = claimDiscard() ?: return
        var launched = false
        try {
            viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
                launched = true
                runDiscardTask(initialNeedsDiscard)
            }
        } finally {
            if (!launched) failDiscarding(UiText.Resource(R.string.provider_auth_failed), initialNeedsDiscard)
        }
    }

    private fun claimDiscard(): Boolean? {
        val previous = internals.getAndUpdate { current ->
            current.copy(phase = transitionPhaseToDiscarding(current.phase))
        }.phase
        return initialNeedsDiscardFor(previous)
    }

    private suspend fun runDiscardTask(initialNeedsDiscard: Boolean) {
        val result = captureResult({}) { performDiscardWork(initialNeedsDiscard) }
        when (result) {
            is Result.Success -> applyDiscardOutcome(result.value)
            is Result.Failure -> failDiscarding(UiText.Resource(R.string.provider_auth_failed), resolveShouldDiscard(initialNeedsDiscard))
        }
    }

    private suspend fun performDiscardWork(initialNeedsDiscard: Boolean): Result<Unit, String> {
        cancelPendingWork()
        val shouldDiscard = resolveShouldDiscard(initialNeedsDiscard)
        val discarded = executeDiscardIfNeeded(shouldDiscard)
        currentCoroutineContext().ensureActive()
        return discarded
    }

    private fun resolveShouldDiscard(initialNeedsDiscard: Boolean): Boolean =
        initialNeedsDiscard || isDraftConnected()

    private suspend fun cancelPendingWork() {
        loadJob?.cancelAndJoin()
        currentConnectJob()?.cancelAndJoin()
    }

    private suspend fun executeDiscardIfNeeded(shouldDiscard: Boolean): Result<Unit, String> {
        if (!shouldDiscard) return Result.Success(Unit)
        return captureResult({ it.message.orEmpty() }) { session.discardProvider(draftId) }.flatMap { it }
    }

    private fun applyDiscardOutcome(discarded: Result<Unit, String>) {
        when (discarded) {
            is Result.Success -> markDiscardedIfDiscarding()
            is Result.Failure -> failDiscarding(authErrorText(discarded.error), needsDiscard = true)
        }
    }

    private fun markDiscardedIfDiscarding() {
        updatePhase { current -> if (isDiscardingPhase(current)) EditorPhase.Discarded else current }
    }

    private fun failDiscarding(error: UiText?, needsDiscard: Boolean) {
        updatePhase { current -> restoreFailedDiscardPhase(current, error, needsDiscard) }
    }

    private fun updatePhase(transform: (EditorPhase) -> EditorPhase) {
        internals.update { current -> current.copy(phase = transform(current.phase)) }
    }

    private fun updatePhaseAndGet(transform: (EditorPhase) -> EditorPhase): EditorPhase =
        internals.updateAndGet { current -> current.copy(phase = transform(current.phase)) }.phase
}
