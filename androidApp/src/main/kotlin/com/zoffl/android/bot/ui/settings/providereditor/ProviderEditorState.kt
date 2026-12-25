package com.zoffl.android.bot.ui.settings.providereditor

import androidx.lifecycle.SavedStateHandle
import com.zoffl.android.bot.R
import com.zoffl.android.bot.gateway.settings.AuthInputKind
import com.zoffl.android.bot.gateway.settings.AuthPrompt
import com.zoffl.android.bot.gateway.settings.ModelProvider
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.gateway.settings.ProviderMethod
import com.zoffl.android.bot.stateful.settings.ProviderAuthState
import com.zoffl.android.bot.stateful.settings.ProviderState
import com.zoffl.android.bot.stateful.settings.availableDefaultModel
import com.zoffl.android.bot.stateful.settings.catalog
import com.zoffl.android.bot.util.UiText

enum class ProviderDefaultRequirement {
    CurrentDefault,
    FirstProvider,
    Optional,
}

enum class ProviderEditorActivity {
    Idle,
    Saving,
    Discarding,
}

sealed interface ProviderKeyPrompt {
    data object Idle : ProviderKeyPrompt
    data object Waiting : ProviderKeyPrompt
    data class Prepared(val prompt: AuthPrompt) : ProviderKeyPrompt
    data class Active(val id: String, val prompt: AuthPrompt, val submitting: Boolean = false) : ProviderKeyPrompt
    data class PreviewFailed(val error: UiText) : ProviderKeyPrompt
}

data class ProviderMethodOption(
    val id: String,
    val name: String,
    val status: String?,
    val interactive: Boolean,
    val configured: Boolean,
    val selected: Boolean,
)

sealed interface ProviderEditorUiState {
    data object Loading : ProviderEditorUiState

    data object Discarding : ProviderEditorUiState

    data class Unavailable(
        val error: UiText,
        val activity: ProviderEditorActivity = ProviderEditorActivity.Idle,
    ) : ProviderEditorUiState

    data class Ready(
        val draftId: String,
        val providerName: String,
        val configured: Boolean,
        val methods: List<ProviderMethodOption>,
        val selectedMethod: ProviderMethodOption,
        val draftConnected: Boolean,
        val defaultRequirement: ProviderDefaultRequirement,
        val useAsDefault: Boolean,
        val keyPrompt: ProviderKeyPrompt,
        val error: UiText? = null,
        val activity: ProviderEditorActivity = ProviderEditorActivity.Idle,
    ) : ProviderEditorUiState

    data object Saved : ProviderEditorUiState

    data object Discarded : ProviderEditorUiState
}

fun findProvider(catalog: ProviderCatalog?, providerId: String): ModelProvider? =
    catalog?.providers?.firstOrNull { it.id == providerId }

fun resolveDefaultRequirement(catalog: ProviderCatalog, providerId: String): ProviderDefaultRequirement {
    val defaultProvider = catalog.availableDefaultModel()?.provider
    if (defaultProvider == providerId) return ProviderDefaultRequirement.CurrentDefault
    return if (defaultProvider == null && !hasOtherConfiguredProvider(catalog, providerId)) {
        ProviderDefaultRequirement.FirstProvider
    } else {
        ProviderDefaultRequirement.Optional
    }
}

private fun hasOtherConfiguredProvider(catalog: ProviderCatalog, providerId: String): Boolean =
    catalog.providers.any { it.configured && it.id != providerId }

fun buildProviderMethodOptions(
    methods: List<ProviderMethod>,
    selectedMethodId: String?,
): List<ProviderMethodOption> {
    val sorted = methods.sortedBy { it.id != "oauth" }
    val selected = sorted.firstOrNull { it.id == selectedMethodId }
        ?: sorted.firstOrNull { it.configured }
        ?: sorted.firstOrNull { it.id == "oauth" }
        ?: sorted.first()
    return sorted.map { method ->
        ProviderMethodOption(
            id = method.id,
            name = method.name,
            status = method.status.takeIf(String::isNotBlank),
            interactive = method.interactive,
            configured = method.configured,
            selected = method.id == selected.id,
        )
    }
}

fun resolveProviderKeyPrompt(
    apiKeySelected: Boolean,
    draftConnected: Boolean,
    connectingToken: String?,
    preparedKeyPrompt: AuthPrompt?,
    keyPreviewError: UiText?,
    activeAuth: ProviderAuthState.Active?,
): ProviderKeyPrompt {
    if (!apiKeySelected || draftConnected) return ProviderKeyPrompt.Idle
    if (connectingToken != null) return resolveConnectingKeyPrompt(activeAuth)
    return resolvePreparedKeyPrompt(preparedKeyPrompt, keyPreviewError)
}

private fun resolveConnectingKeyPrompt(activeAuth: ProviderAuthState.Active?): ProviderKeyPrompt {
    val activePrompt = activeAuth?.activePrompt ?: return ProviderKeyPrompt.Waiting
    return ProviderKeyPrompt.Active(activePrompt.id, activePrompt.prompt, activePrompt.submitting)
}

private fun resolvePreparedKeyPrompt(preparedKeyPrompt: AuthPrompt?, keyPreviewError: UiText?): ProviderKeyPrompt = when {
    preparedKeyPrompt != null -> ProviderKeyPrompt.Prepared(preparedKeyPrompt)
    keyPreviewError != null -> ProviderKeyPrompt.PreviewFailed(keyPreviewError)
    else -> ProviderKeyPrompt.Idle
}

sealed interface EditorPhase {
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

data class EditorInternals(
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
        return unavailableEditorState(loaded)
    }
    return buildReadyEditorState(providerId, draftId, catalog, provider, auth, loaded)
}

private fun unavailableEditorState(loaded: EditorPhase.Loaded): ProviderEditorUiState.Unavailable =
    ProviderEditorUiState.Unavailable(
        error = loaded.error ?: loaded.loadError ?: UiText.Resource(R.string.providers_dialog_setup_unavailable),
        activity = loaded.activity,
    )

private fun buildReadyEditorState(
    providerId: String,
    draftId: String,
    catalog: ProviderCatalog,
    provider: ModelProvider,
    auth: ProviderAuthState,
    loaded: EditorPhase.Loaded,
): ProviderEditorUiState.Ready {
    val options = buildProviderMethodOptions(provider.methods, loaded.selectedMethodId)
    val selectedOption = options.first { it.selected }
    val draftConnected = catalog.connectedDraftId == draftId
    val defaultRequirement = resolveDefaultRequirement(catalog, providerId)
    val apiKeySelected = selectedOption.id == "api_key"
    val activeAuth = ownedActiveAuth(loaded.connectingToken, auth)
    val promptError = activePromptError(apiKeySelected, activeAuth)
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

private fun activePromptError(apiKeySelected: Boolean, activeAuth: ProviderAuthState.Active?): UiText? {
    if (!apiKeySelected) return null
    val message = activeAuth?.activePrompt?.error ?: return null
    return UiText.Literal(message)
}

fun projectEditorState(providerId: String, draftId: String, internals: EditorInternals): ProviderEditorUiState =
    when (val phase = internals.phase) {
        is EditorPhase.Loading -> ProviderEditorUiState.Loading
        is EditorPhase.DiscardingUnloaded -> ProviderEditorUiState.Discarding
        EditorPhase.Saved -> ProviderEditorUiState.Saved
        EditorPhase.Discarded -> ProviderEditorUiState.Discarded
        is EditorPhase.Loaded -> projectLoadedEditorState(providerId, draftId, internals.providerState, internals.authState, phase)
    }

fun initialEditorPhase(savedState: SavedStateHandle): EditorPhase = when {
    savedState.get<Boolean>("saved") == true -> EditorPhase.Saved
    savedState.get<Boolean>("discarded") == true -> EditorPhase.Discarded
    else -> EditorPhase.Loading(
        selectedMethodId = savedState.get<String>("selected-method"),
        selectedAsDefault = savedState.get<Boolean>("selected-default") == true,
    )
}

fun authErrorText(message: String?): UiText =
    if (message.isNullOrBlank()) UiText.Resource(R.string.provider_auth_failed) else UiText.Literal(message)

fun loadErrorText(message: String?): UiText =
    if (message.isNullOrBlank()) UiText.Resource(R.string.provider_selection_error_load) else UiText.Literal(message)

fun isBlankSecretAnswer(prompt: AuthPrompt.Input, answer: String): Boolean =
    prompt.kind == AuthInputKind.Secret && answer.isBlank()

fun containsSelectOption(select: AuthPrompt.Select, optionId: String): Boolean =
    select.options.any { it.id == optionId }

fun transitionPhaseToDiscarding(phase: EditorPhase): EditorPhase = when (phase) {
    is EditorPhase.Loading -> EditorPhase.DiscardingUnloaded(phase.selectedMethodId, phase.selectedAsDefault)
    is EditorPhase.Loaded -> discardLoadedPhase(phase)
    is EditorPhase.DiscardingUnloaded, EditorPhase.Saved, EditorPhase.Discarded -> phase
}

private fun discardLoadedPhase(phase: EditorPhase.Loaded): EditorPhase.Loaded =
    if (phase.activity == ProviderEditorActivity.Idle) {
        phase.copy(activity = ProviderEditorActivity.Discarding, connectingToken = null, error = null)
    } else {
        phase
    }

fun initialNeedsDiscardFor(previous: EditorPhase): Boolean? = when (previous) {
    is EditorPhase.Loading -> false
    is EditorPhase.Loaded -> loadedNeedsDiscard(previous)
    is EditorPhase.DiscardingUnloaded, EditorPhase.Saved, EditorPhase.Discarded -> null
}

private fun loadedNeedsDiscard(phase: EditorPhase.Loaded): Boolean? {
    if (phase.activity != ProviderEditorActivity.Idle) return null
    return phase.connectingToken != null || phase.needsDiscard
}

fun canSaveReady(ready: ProviderEditorUiState.Ready, connectingToken: String?): Boolean =
    ready.activity == ProviderEditorActivity.Idle && connectingToken == null && hasSavableMethodState(ready)

private fun hasSavableMethodState(ready: ProviderEditorUiState.Ready): Boolean =
    (ready.selectedMethod.interactive && ready.draftConnected) || ready.selectedMethod.configured

fun hasInteractiveApiKeyMethod(provider: ModelProvider?): Boolean =
    provider != null && provider.methods.any { it.id == "api_key" && it.interactive }

fun idleUnconnectedPhase(phase: EditorPhase): EditorPhase.Loaded? =
    (phase as? EditorPhase.Loaded)?.takeIf(::isIdleUnconnected)

private fun isIdleUnconnected(phase: EditorPhase.Loaded): Boolean =
    phase.activity == ProviderEditorActivity.Idle && phase.connectingToken == null

fun idleLoadedPhase(phase: EditorPhase): EditorPhase.Loaded? =
    (phase as? EditorPhase.Loaded)?.takeIf { it.activity == ProviderEditorActivity.Idle }

fun isReadyForApiKeyEntry(ready: ProviderEditorUiState.Ready): Boolean =
    isIdleUnconnectedReady(ready) && isInteractiveApiKeyMethod(ready.selectedMethod)

private fun isIdleUnconnectedReady(ready: ProviderEditorUiState.Ready): Boolean =
    ready.activity == ProviderEditorActivity.Idle && !ready.draftConnected

private fun isInteractiveApiKeyMethod(method: ProviderMethodOption): Boolean =
    method.id == "api_key" && method.interactive

fun canSubmitActiveInput(prompt: ProviderKeyPrompt.Active, answer: String): Boolean {
    val input = prompt.prompt as? AuthPrompt.Input ?: return false
    return !prompt.submitting && !isBlankSecretAnswer(input, answer)
}

fun canChooseActiveOption(prompt: ProviderKeyPrompt.Active, optionId: String): Boolean {
    val select = prompt.prompt as? AuthPrompt.Select ?: return false
    return !prompt.submitting && containsSelectOption(select, optionId)
}

fun connectingTokenOf(phase: EditorPhase): String? =
    (phase as? EditorPhase.Loaded)?.connectingToken

fun isSavableLoadedPhase(ready: ProviderEditorUiState.Ready, phase: EditorPhase): Boolean =
    phase is EditorPhase.Loaded && canSaveReady(ready, phase.connectingToken)

fun isSavingPhase(phase: EditorPhase): Boolean =
    phase is EditorPhase.Loaded && phase.activity == ProviderEditorActivity.Saving

fun isDiscardingPhase(phase: EditorPhase): Boolean =
    phase is EditorPhase.DiscardingUnloaded || (phase is EditorPhase.Loaded && phase.activity == ProviderEditorActivity.Discarding)

fun restoreFailedDiscardPhase(current: EditorPhase, error: UiText?, needsDiscard: Boolean): EditorPhase = when (current) {
    is EditorPhase.Loaded -> if (current.activity == ProviderEditorActivity.Discarding) {
        current.copy(activity = ProviderEditorActivity.Idle, connectingToken = null, error = error, needsDiscard = needsDiscard)
    } else current
    is EditorPhase.DiscardingUnloaded -> EditorPhase.Loaded(
        selectedMethodId = current.selectedMethodId,
        selectedAsDefault = current.selectedAsDefault,
        error = error,
        needsDiscard = needsDiscard,
    )
    else -> current
}
