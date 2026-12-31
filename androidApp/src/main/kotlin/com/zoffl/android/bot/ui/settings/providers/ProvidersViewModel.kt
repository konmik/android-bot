package com.zoffl.android.bot.ui.settings.providers

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.android.bot.R
import com.zoffl.android.bot.gateway.settings.ModelEffort
import com.zoffl.android.bot.gateway.settings.ModelProvider
import com.zoffl.android.bot.gateway.settings.ModelRef
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.gateway.settings.ProviderMethod
import com.zoffl.android.bot.gateway.settings.modelRefOf
import com.zoffl.android.bot.stateful.settings.ProviderModelsClient
import com.zoffl.android.bot.stateful.settings.ProviderState
import com.zoffl.android.bot.stateful.settings.catalog
import com.zoffl.android.bot.stateful.settings.setupError
import com.zoffl.android.bot.ui.settings.ProviderRoute
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.UiText
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.flatMap
import com.zoffl.android.bot.util.handleFailure
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class EffortOptionUi(
    val level: String,
    val label: String,
    val selected: Boolean,
)

data class ModelEffortUi(
    val model: ModelRef,
    val selectedLabel: String,
    val enabled: Boolean,
    val options: List<EffortOptionUi>,
)

data class DefaultModelSectionUi(
    val modelName: UiText,
    val providerName: String?,
    val enabled: Boolean,
    val effort: ModelEffortUi?,
    val effortError: String? = null,
)

data class ConfiguredProviderRow(
    val name: String,
    val status: String?,
    val enabled: Boolean,
    val destination: ProviderRoute,
)

data class ProvidersSectionUi(
    val providers: List<ConfiguredProviderRow>,
    val showEmptyState: Boolean,
    val refreshing: Boolean,
    val addEnabled: Boolean,
)

sealed interface ProvidersUiState {
    data object Loading : ProvidersUiState
    data class Failed(val error: UiText) : ProvidersUiState
    data class Loaded(
        val providers: ProvidersSectionUi,
        val defaultModel: DefaultModelSectionUi,
        val selectionError: String?,
    ) : ProvidersUiState
}

private data class ProvidersInternals(
    val source: ProviderState,
    val savingEffort: Boolean = false,
    val errorModel: ModelRef? = null,
    val error: String? = null,
)

fun providerMethodDestination(providerId: String, method: ProviderMethod): ProviderRoute =
    if (method.interactive) {
        ProviderRoute.Authentication(providerId, method.id)
    } else {
        ProviderRoute.Setup(providerId, method.id)
    }

private fun formatEffortLabel(level: String): String =
    level.replaceFirstChar { it.uppercase() }

private fun unavailableProvidersState(source: ProviderState): ProvidersUiState {
    val error = source.setupError()
    return if (error != null) ProvidersUiState.Failed(error) else ProvidersUiState.Loading
}

private fun defaultModelNameOf(catalog: ProviderCatalog, selected: ModelRef?): UiText =
    if (selected == null) UiText.Resource(R.string.providers_no_default_model)
    else UiText.Literal(findModelName(catalog, selected))

private fun findModelName(catalog: ProviderCatalog, selected: ModelRef): String =
    catalog.displayModels.firstOrNull { modelRefOf(it) == selected }?.name ?: selected.modelId

private fun defaultProviderNameOf(catalog: ProviderCatalog, selected: ModelRef?): String? =
    selected?.let { findProviderName(catalog, it.provider) }

private fun findProviderName(catalog: ProviderCatalog, providerId: String): String =
    catalog.providers.firstOrNull { it.id == providerId }?.name ?: providerId

private fun activeModelEffortOf(
    catalog: ProviderCatalog,
    selected: ModelRef?,
    savingEffort: Boolean,
): ModelEffortUi? {
    val effort = activeEffortForSelected(catalog, selected) ?: return null
    return ModelEffortUi(
        model = effort.model,
        selectedLabel = formatEffortLabel(effort.level),
        enabled = !catalog.refreshing && !savingEffort,
        options = effortOptionsOf(effort),
    )
}

private fun activeEffortForSelected(catalog: ProviderCatalog, selected: ModelRef?): ModelEffort? {
    val effort = catalog.modelEffort ?: return null
    if (effort.model != selected) return null
    return effort.takeIf { it.supportedLevels.isNotEmpty() }
}

private fun effortOptionsOf(effort: ModelEffort): List<EffortOptionUi> =
    effort.supportedLevels.map { level ->
        EffortOptionUi(level, formatEffortLabel(level), selected = level == effort.level)
    }

private fun activeEffortErrorOf(
    effort: ModelEffortUi?,
    internals: ProvidersInternals,
): String? = if (effort != null && internals.errorModel == effort.model) internals.error else null

private fun providerDestinationOf(provider: ModelProvider): ProviderRoute {
    val method = provider.methods.singleOrNull() ?: return ProviderRoute.ProviderMethods(provider.id)
    return providerMethodDestination(provider.id, method)
}

private fun configuredProviderRowOf(provider: ModelProvider, interactive: Boolean): ConfiguredProviderRow =
    ConfiguredProviderRow(
        name = provider.name,
        status = nonBlankStatusOf(provider),
        enabled = isProviderInteractive(provider, interactive),
        destination = providerDestinationOf(provider),
    )

private fun nonBlankStatusOf(provider: ModelProvider): String? =
    provider.status?.takeIf { it.isNotBlank() }

private fun isProviderInteractive(provider: ModelProvider, interactive: Boolean): Boolean =
    interactive && provider.methods.isNotEmpty()

private fun configuredProviderRowsOf(catalog: ProviderCatalog, interactive: Boolean): List<ConfiguredProviderRow> =
    catalog.providers.filter(ModelProvider::configured).map { configuredProviderRowOf(it, interactive) }

private fun projectProvidersUiState(internals: ProvidersInternals): ProvidersUiState {
    val catalog = internals.source.catalog() ?: return unavailableProvidersState(internals.source)
    val selected = catalog.defaultModel
    val interactive = !catalog.refreshing
    val configuredProviders = configuredProviderRowsOf(catalog, interactive)
    val effort = activeModelEffortOf(catalog, selected, internals.savingEffort)
    return ProvidersUiState.Loaded(
        providers = ProvidersSectionUi(
            providers = configuredProviders,
            showEmptyState = configuredProviders.isEmpty() && !catalog.refreshing,
            refreshing = catalog.refreshing,
            addEnabled = interactive,
        ),
        defaultModel = DefaultModelSectionUi(
            modelName = defaultModelNameOf(catalog, selected),
            providerName = defaultProviderNameOf(catalog, selected),
            enabled = interactive,
            effort = effort,
            effortError = activeEffortErrorOf(effort, internals),
        ),
        selectionError = catalog.selectionError,
    )
}

private fun isSelectableEffort(source: ProviderState, model: ModelRef, level: String): Boolean {
    val catalog = interactiveCatalogOf(source) ?: return false
    val effort = catalog.modelEffort ?: return false
    return matchesActiveEffortModel(catalog, effort, model) && isDistinctSupportedLevel(effort, level)
}

private fun interactiveCatalogOf(source: ProviderState): ProviderCatalog? =
    source.catalog()?.takeIf { !it.refreshing }

private fun matchesActiveEffortModel(catalog: ProviderCatalog, effort: ModelEffort, model: ModelRef): Boolean =
    effort.model == catalog.defaultModel && effort.model == model

private fun isDistinctSupportedLevel(effort: ModelEffort, level: String): Boolean =
    level in effort.supportedLevels && effort.level != level

class ProvidersViewModel(private val session: ProviderModelsClient) : ViewModel() {
    private val internals = MutableStateFlow(ProvidersInternals(source = session.state.value))
    val state: StateFlow<ProvidersUiState> = internals
        .map(::projectProvidersUiState)
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, projectProvidersUiState(internals.value))

    init {
        viewModelScope.launch {
            captureResult({ it.message ?: "Could not load providers." }) {
                session.load()
            }.flatMap { it }.handleFailure { }
        }
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            session.state.collect { providerState ->
                internals.update { current ->
                    val previousDefault = current.source.catalog()?.defaultModel
                    val nextDefault = providerState.catalog()?.defaultModel
                    if (previousDefault != nextDefault) {
                        current.copy(source = providerState, errorModel = null, error = null)
                    } else {
                        current.copy(source = providerState)
                    }
                }
            }
        }
    }

    fun selectEffort(model: ModelRef, level: String) {
        if (!claimEffortSave(model, level)) return
        var launched = false
        try {
            viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
                launched = true
                runEffortUpdate(model, level)
            }
        } finally {
            if (!launched) clearSavingEffort()
        }
    }

    private fun claimEffortSave(model: ModelRef, level: String): Boolean {
        val previous = internals.getAndUpdate { current ->
            if (current.savingEffort || !isSelectableEffort(current.source, model, level)) current
            else current.copy(savingEffort = true, errorModel = null, error = null)
        }
        return !previous.savingEffort && isSelectableEffort(previous.source, model, level)
    }

    private suspend fun runEffortUpdate(model: ModelRef, level: String) {
        try {
            val result = captureResult({ it.message ?: "Could not update effort." }) {
                session.setModelEffort(model, level)
            }.flatMap { it }
            applyEffortResult(model, result)
        } finally {
            clearSavingEffort()
        }
    }

    private fun applyEffortResult(model: ModelRef, result: Result<Unit, String>) {
        internals.update { current ->
            when (result) {
                is Result.Success -> current.copy(savingEffort = false, errorModel = null, error = null)
                is Result.Failure -> applyEffortFailure(current, model, result.error)
            }
        }
    }

    private fun applyEffortFailure(current: ProvidersInternals, model: ModelRef, error: String): ProvidersInternals =
        if (current.source.catalog()?.defaultModel == model) {
            current.copy(savingEffort = false, errorModel = model, error = error)
        } else {
            current.copy(savingEffort = false, errorModel = null, error = null)
        }

    private fun clearSavingEffort() {
        internals.update { current -> if (current.savingEffort) current.copy(savingEffort = false) else current }
    }
}
