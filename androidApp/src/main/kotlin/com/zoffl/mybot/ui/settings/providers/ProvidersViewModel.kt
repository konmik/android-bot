package com.zoffl.mybot.ui.settings.providers

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.gateway.settings.ModelEffort
import com.zoffl.mybot.gateway.settings.ModelRef
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.modelRefOf
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.ProviderState
import com.zoffl.mybot.ui.settings.ProviderRoute
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.stateful
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

data class ConfiguredProviderRow(
    val id: String,
    val name: String,
    val status: String,
    val enabled: Boolean,
    val destination: ProviderRoute,
)

sealed interface ProvidersUiState {
    data object Loading : ProvidersUiState
    data class Failed(val error: String) : ProvidersUiState
    data class Loaded(
        val defaultModelName: String,
        val defaultProviderName: String,
        val effort: ModelEffort?,
        val configuredProviders: List<ConfiguredProviderRow>,
        val refreshing: Boolean,
        val selectionError: String?,
    ) : ProvidersUiState
}

private fun providerCatalog(source: ProviderState): ProviderCatalog? = when (source) {
    is Readiness.Ready -> source.state.catalog
    is Readiness.Partial -> source.state.catalog
    Readiness.Loading, Readiness.NotSetUp -> null
}

private fun providersUiState(source: ProviderState): ProvidersUiState {
    val catalog = providerCatalog(source)
    if (catalog == null) {
        val error = (source as? Readiness.Partial)?.state?.error
        return if (error != null) ProvidersUiState.Failed(error) else ProvidersUiState.Loading
    }
    val selected = catalog.defaultModel
    val defaultModelName = selected?.let { ref ->
        catalog.displayModels.firstOrNull { modelRefOf(it) == ref }?.name ?: ref.modelId
    } ?: "No default model"
    val defaultProviderName = selected?.let { ref ->
        catalog.providers.firstOrNull { it.id == ref.provider }?.name ?: ref.provider
    }.orEmpty()
    val effort = catalog.modelEffort?.takeIf { it.model == selected && it.supportedLevels.isNotEmpty() }
    val configured = catalog.providers.filter { it.configured }.map { provider ->
        val method = provider.methods.singleOrNull()
        val dest = when {
            method == null -> ProviderRoute.ProviderMethods(provider.id)
            method.interactive -> ProviderRoute.Authentication(provider.id, method.id)
            else -> ProviderRoute.Setup(provider.id, method.id)
        }
        ConfiguredProviderRow(
            id = provider.id,
            name = provider.name,
            status = provider.status.orEmpty(),
            enabled = !catalog.refreshing && provider.methods.isNotEmpty(),
            destination = dest,
        )
    }
    return ProvidersUiState.Loaded(
        defaultModelName = defaultModelName,
        defaultProviderName = defaultProviderName,
        effort = effort,
        configuredProviders = configured,
        refreshing = catalog.refreshing,
        selectionError = catalog.selectionError,
    )
}

class ProvidersViewModel(private val session: ProviderModelsClient) : ViewModel() {
    private val stateful: Stateful<ProvidersUiState> = stateful(
        scope = viewModelScope,
        initial = providersUiState(session.state.value),
        reduce = { providersUiState(it) },
        combined = session.state,
    )
    val state: StateFlow<ProvidersUiState> = stateful.state

    init {
        viewModelScope.launch { session.load().handleFailure { } }
    }

    suspend fun selectEffort(model: ModelRef, level: String): Result<Unit, String> =
        session.setModelEffort(model, level)
}
