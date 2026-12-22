package com.zoffl.mybot.ui.settings.providers

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.R
import com.zoffl.mybot.gateway.settings.ModelEffort
import com.zoffl.mybot.gateway.settings.ModelProvider
import com.zoffl.mybot.gateway.settings.ModelRef
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.modelRefOf
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.ProviderState
import com.zoffl.mybot.stateful.settings.catalog
import com.zoffl.mybot.ui.settings.ProviderRoute
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.UiText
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
    data class Failed(val error: UiText) : ProvidersUiState
    data class Loaded(
        val defaultModelName: UiText,
        val defaultProviderName: String,
        val effort: ModelEffort?,
        val configuredProviders: List<ConfiguredProviderRow>,
        val refreshing: Boolean,
        val selectionError: String?,
    ) : ProvidersUiState
}

private fun unavailableProvidersState(source: ProviderState): ProvidersUiState {
    val error = if (source is Readiness.Partial) source.state.error else null
    return if (error != null) ProvidersUiState.Failed(error) else ProvidersUiState.Loading
}

private fun defaultModelNameOf(catalog: ProviderCatalog, selected: ModelRef?): UiText {
    if (selected == null) return UiText.Resource(R.string.providers_no_default_model)
    for (model in catalog.displayModels) {
        if (modelRefOf(model) == selected) return UiText.Literal(model.name)
    }
    return UiText.Literal(selected.modelId)
}

private fun defaultProviderNameOf(catalog: ProviderCatalog, selected: ModelRef?): String {
    if (selected == null) return ""
    for (provider in catalog.providers) {
        if (provider.id == selected.provider) return provider.name
    }
    return selected.provider
}

private fun activeModelEffortOf(catalog: ProviderCatalog, selected: ModelRef?): ModelEffort? {
    val effort = catalog.modelEffort ?: return null
    if (effort.model == selected && effort.supportedLevels.isNotEmpty()) return effort
    return null
}

private fun providerDestinationOf(provider: ModelProvider): ProviderRoute {
    val method = provider.methods.singleOrNull() ?: return ProviderRoute.ProviderMethods(provider.id)
    return if (method.interactive) {
        ProviderRoute.Authentication(provider.id, method.id)
    } else {
        ProviderRoute.Setup(provider.id, method.id)
    }
}

private fun configuredProviderRowOf(provider: ModelProvider, refreshing: Boolean): ConfiguredProviderRow =
    ConfiguredProviderRow(
        id = provider.id,
        name = provider.name,
        status = provider.status.orEmpty(),
        enabled = !refreshing && provider.methods.isNotEmpty(),
        destination = providerDestinationOf(provider),
    )

private fun configuredProviderRowsOf(catalog: ProviderCatalog): List<ConfiguredProviderRow> {
    val rows = ArrayList<ConfiguredProviderRow>()
    for (provider in catalog.providers) {
        if (provider.configured) rows.add(configuredProviderRowOf(provider, catalog.refreshing))
    }
    return rows
}

private fun providersUiState(source: ProviderState): ProvidersUiState {
    val catalog = source.catalog() ?: return unavailableProvidersState(source)
    val selected = catalog.defaultModel
    return ProvidersUiState.Loaded(
        defaultModelName = defaultModelNameOf(catalog, selected),
        defaultProviderName = defaultProviderNameOf(catalog, selected),
        effort = activeModelEffortOf(catalog, selected),
        configuredProviders = configuredProviderRowsOf(catalog),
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
