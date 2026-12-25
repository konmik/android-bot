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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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
)

data class ModelEffortUi(
    val model: ModelRef,
    val selectedLevel: String,
    val selectedLabel: String,
    val options: List<EffortOptionUi>,
    val error: String? = null,
)

data class DefaultModelSectionUi(
    val modelName: UiText,
    val providerName: String?,
    val effort: ModelEffortUi?,
)

data class ConfiguredProviderRow(
    val name: String,
    val status: String?,
    val configurable: Boolean,
    val destination: ProviderRoute,
)

sealed interface ProvidersUiState {
    data object Loading : ProvidersUiState
    data class Failed(val error: UiText) : ProvidersUiState
    data class Loaded(
        val defaultModel: DefaultModelSectionUi,
        val configuredProviders: List<ConfiguredProviderRow>,
        val refreshing: Boolean,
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

private fun defaultModelNameOf(catalog: ProviderCatalog, selected: ModelRef?): UiText {
    if (selected == null) return UiText.Resource(R.string.providers_no_default_model)
    for (model in catalog.displayModels) {
        if (modelRefOf(model) == selected) return UiText.Literal(model.name)
    }
    return UiText.Literal(selected.modelId)
}

private fun defaultProviderNameOf(catalog: ProviderCatalog, selected: ModelRef?): String? {
    if (selected == null) return null
    for (provider in catalog.providers) {
        if (provider.id == selected.provider) return provider.name
    }
    return selected.provider
}

private fun activeModelEffortOf(
    catalog: ProviderCatalog,
    selected: ModelRef?,
    internals: ProvidersInternals,
): ModelEffortUi? {
    val effort: ModelEffort = catalog.modelEffort ?: return null
    if (effort.model != selected || effort.supportedLevels.isEmpty()) return null
    return ModelEffortUi(
        model = effort.model,
        selectedLevel = effort.level,
        selectedLabel = formatEffortLabel(effort.level),
        options = effort.supportedLevels.map { level -> EffortOptionUi(level, formatEffortLabel(level)) },
        error = if (internals.errorModel == effort.model) internals.error else null,
    )
}

private fun providerDestinationOf(provider: ModelProvider): ProviderRoute {
    val method = provider.methods.singleOrNull() ?: return ProviderRoute.ProviderMethods(provider.id)
    return providerMethodDestination(provider.id, method)
}

private fun configuredProviderRowOf(provider: ModelProvider): ConfiguredProviderRow =
    ConfiguredProviderRow(
        name = provider.name,
        status = provider.status?.takeIf { it.isNotBlank() },
        configurable = provider.methods.isNotEmpty(),
        destination = providerDestinationOf(provider),
    )

private fun configuredProviderRowsOf(catalog: ProviderCatalog): List<ConfiguredProviderRow> {
    val rows = ArrayList<ConfiguredProviderRow>()
    for (provider in catalog.providers) {
        if (provider.configured) rows.add(configuredProviderRowOf(provider))
    }
    return rows
}

private fun projectProvidersUiState(internals: ProvidersInternals): ProvidersUiState {
    val catalog = internals.source.catalog() ?: return unavailableProvidersState(internals.source)
    val selected = catalog.defaultModel
    return ProvidersUiState.Loaded(
        defaultModel = DefaultModelSectionUi(
            modelName = defaultModelNameOf(catalog, selected),
            providerName = defaultProviderNameOf(catalog, selected),
            effort = activeModelEffortOf(catalog, selected, internals),
        ),
        configuredProviders = configuredProviderRowsOf(catalog),
        refreshing = catalog.refreshing,
        selectionError = catalog.selectionError,
    )
}

private fun isSelectableEffort(source: ProviderState, model: ModelRef, level: String): Boolean {
    val catalog = source.catalog() ?: return false
    val effort = catalog.modelEffort ?: return false
    return matchesActiveEffortModel(catalog, effort, model) && isDistinctSupportedLevel(effort, level)
}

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

    suspend fun selectEffort(model: ModelRef, level: String): Result<Unit, String> {
        currentCoroutineContext().ensureActive()
        val claim = claimEffortSave(model, level) ?: return Result.Success(Unit)
        claim.handleFailure { return Result.Failure(it) }
        return executeEffortSave(model, level)
    }

    private fun claimEffortSave(model: ModelRef, level: String): Result<Unit, String>? {
        val previous = internals.getAndUpdate { current ->
            if (current.savingEffort || !isSelectableEffort(current.source, model, level)) current
            else current.copy(savingEffort = true, errorModel = null, error = null)
        }
        if (previous.savingEffort) return Result.Failure("Effort is already being updated.")
        return if (isSelectableEffort(previous.source, model, level)) Result.Success(Unit) else null
    }

    private suspend fun executeEffortSave(model: ModelRef, level: String): Result<Unit, String> {
        var outcome: Result<Unit, String> = Result.Failure("Could not update effort.")
        var launched = false
        try {
            val job = viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
                launched = true
                outcome = runEffortUpdate(model, level)
            }
            job.join()
            if (job.isCancelled) throw CancellationException("Effort update was cancelled.")
            return outcome
        } finally {
            if (!launched) clearSavingEffort()
        }
    }

    private suspend fun runEffortUpdate(model: ModelRef, level: String): Result<Unit, String> = try {
        val result = captureResult({ it.message ?: "Could not update effort." }) {
            session.setModelEffort(model, level)
        }.flatMap { it }
        applyEffortResult(model, result)
        result
    } finally {
        clearSavingEffort()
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
