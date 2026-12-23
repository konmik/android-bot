package com.zoffl.mybot.ui.settings.providers

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.R
import com.zoffl.mybot.gateway.settings.ModelEffort
import com.zoffl.mybot.gateway.settings.ModelProvider
import com.zoffl.mybot.gateway.settings.ModelRef
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderMethod
import com.zoffl.mybot.gateway.settings.modelRefOf
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.ProviderState
import com.zoffl.mybot.stateful.settings.catalog
import com.zoffl.mybot.stateful.settings.setupError
import com.zoffl.mybot.ui.settings.ProviderRoute
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.UiText
import com.zoffl.mybot.util.handleFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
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
    val saving: Boolean = false,
    val error: String? = null,
)

data class DefaultModelSectionUi(
    val modelName: UiText,
    val providerName: String?,
    val effort: ModelEffortUi?,
)

data class ConfiguredProviderRow(
    val id: String,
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

private data class EffortSubmissionState(
    val saving: Boolean = false,
    val errorModel: ModelRef? = null,
    val error: String? = null,
)

@OptIn(ExperimentalForInheritanceCoroutinesApi::class)
private class DerivedProvidersStateFlow(
    private val sessionState: StateFlow<ProviderState>,
    private val effortState: StateFlow<EffortSubmissionState>,
) : StateFlow<ProvidersUiState> {
    override val value: ProvidersUiState
        get() = providersUiState(sessionState.value, effortState.value)

    override val replayCache: List<ProvidersUiState>
        get() = listOf(value)

    override suspend fun collect(collector: FlowCollector<ProvidersUiState>): Nothing {
        combine(sessionState, effortState, ::providersUiState).distinctUntilChanged().collect(collector)
        awaitCancellation()
    }
}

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
    effortState: EffortSubmissionState,
): ModelEffortUi? {
    val effort: ModelEffort = catalog.modelEffort ?: return null
    if (effort.model != selected || effort.supportedLevels.isEmpty()) return null
    return ModelEffortUi(
        model = effort.model,
        selectedLevel = effort.level,
        selectedLabel = formatEffortLabel(effort.level),
        options = effort.supportedLevels.map { level -> EffortOptionUi(level, formatEffortLabel(level)) },
        saving = effortState.saving,
        error = if (effortState.errorModel == effort.model) effortState.error else null,
    )
}

private fun providerDestinationOf(provider: ModelProvider): ProviderRoute {
    val method = provider.methods.singleOrNull() ?: return ProviderRoute.ProviderMethods(provider.id)
    return providerMethodDestination(provider.id, method)
}

private fun configuredProviderRowOf(provider: ModelProvider): ConfiguredProviderRow =
    ConfiguredProviderRow(
        id = provider.id,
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

private fun providersUiState(
    source: ProviderState,
    effortState: EffortSubmissionState,
): ProvidersUiState {
    val catalog = source.catalog() ?: return unavailableProvidersState(source)
    val selected = catalog.defaultModel
    return ProvidersUiState.Loaded(
        defaultModel = DefaultModelSectionUi(
            modelName = defaultModelNameOf(catalog, selected),
            providerName = defaultProviderNameOf(catalog, selected),
            effort = activeModelEffortOf(catalog, selected, effortState),
        ),
        configuredProviders = configuredProviderRowsOf(catalog),
        refreshing = catalog.refreshing,
        selectionError = catalog.selectionError,
    )
}

private fun isSelectableEffort(source: ProviderState, model: ModelRef, level: String): Boolean {
    val catalog = source.catalog() ?: return false
    val effort = catalog.modelEffort ?: return false
    return effort.model == catalog.defaultModel &&
        effort.model == model &&
        level in effort.supportedLevels &&
        effort.level != level
}

class ProvidersViewModel(private val session: ProviderModelsClient) : ViewModel() {
    private val effortState = MutableStateFlow(EffortSubmissionState())
    val state: StateFlow<ProvidersUiState> = DerivedProvidersStateFlow(session.state, effortState)

    init {
        viewModelScope.launch { session.load().handleFailure { } }
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            session.state
                .map { it.catalog()?.defaultModel }
                .distinctUntilChanged()
                .drop(1)
                .collect {
                    effortState.update { current ->
                        if (current.error != null || current.errorModel != null) {
                            current.copy(errorModel = null, error = null)
                        } else {
                            current
                        }
                    }
                }
        }
    }

    fun submitEffort(model: ModelRef, level: String) {
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            selectEffort(model, level)
        }
    }

    suspend fun selectEffort(model: ModelRef, level: String): Result<Unit, String> {
        currentCoroutineContext().ensureActive()
        if (!isSelectableEffort(session.state.value, model, level)) return Result.Success(Unit)
        val previous = effortState.getAndUpdate { current ->
            if (current.saving) current else EffortSubmissionState(saving = true)
        }
        if (previous.saving) return Result.Failure("Effort is already being updated.")
        var launched = false
        try {
            if (!isSelectableEffort(session.state.value, model, level)) {
                effortState.value = EffortSubmissionState()
                return Result.Success(Unit)
            }
            var outcome: Result<Unit, String> = Result.Failure("Could not update effort.")
            val job = viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
                launched = true
                try {
                    val result = session.setModelEffort(model, level)
                    outcome = result
                    effortState.value = when (result) {
                        is Result.Success -> EffortSubmissionState()
                        is Result.Failure -> EffortSubmissionState(errorModel = model, error = result.error)
                    }
                } finally {
                    effortState.update { current ->
                        if (current.saving) current.copy(saving = false) else current
                    }
                }
            }
            job.join()
            if (job.isCancelled) throw CancellationException("Effort update was cancelled.")
            return outcome
        } finally {
            if (!launched) {
                effortState.update { current ->
                    if (current.saving) current.copy(saving = false) else current
                }
            }
        }
    }
}
