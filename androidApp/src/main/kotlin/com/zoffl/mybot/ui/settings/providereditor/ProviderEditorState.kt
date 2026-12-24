package com.zoffl.mybot.ui.settings.providereditor

import com.zoffl.mybot.gateway.settings.AuthPrompt
import com.zoffl.mybot.gateway.settings.ModelProvider
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderMethod
import com.zoffl.mybot.stateful.settings.ProviderAuthState
import com.zoffl.mybot.stateful.settings.availableDefaultModel
import com.zoffl.mybot.util.UiText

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
    val hasOtherConfigured = catalog.providers.any { it.configured && it.id != providerId }
    return when {
        defaultProvider == providerId -> ProviderDefaultRequirement.CurrentDefault
        defaultProvider == null && !hasOtherConfigured -> ProviderDefaultRequirement.FirstProvider
        else -> ProviderDefaultRequirement.Optional
    }
}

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
    if (connectingToken != null) {
        val activePrompt = activeAuth?.activePrompt
        return if (activePrompt != null) {
            ProviderKeyPrompt.Active(activePrompt.id, activePrompt.prompt, activePrompt.submitting)
        } else {
            ProviderKeyPrompt.Waiting
        }
    }
    if (preparedKeyPrompt != null) return ProviderKeyPrompt.Prepared(preparedKeyPrompt)
    if (keyPreviewError != null) return ProviderKeyPrompt.PreviewFailed(keyPreviewError)
    return ProviderKeyPrompt.Idle
}
