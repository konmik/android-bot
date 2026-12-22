package com.zoffl.mybot.ui.settings.providerselection

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.R
import com.zoffl.mybot.gateway.settings.ModelProvider
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderQuery
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.ui.settings.components.ProviderQueryCoordinator
import com.zoffl.mybot.ui.settings.components.ProviderQueryState
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.UiText
import com.zoffl.mybot.util.stateful
import kotlinx.coroutines.flow.StateFlow

sealed interface ProviderSelectionUiState {
    data class Loading(val search: String = "", val searching: Boolean = false) : ProviderSelectionUiState

    data class Loaded(
        val providers: List<ModelProvider>,
        val error: UiText? = null,
        val search: String = "",
        val searching: Boolean = false,
    ) : ProviderSelectionUiState

    data class Failed(
        val error: UiText,
        val search: String = "",
        val searching: Boolean = false,
    ) : ProviderSelectionUiState
}

private fun matchingProviders(catalog: ProviderCatalog): List<ModelProvider> = catalog.providerMatches.distinct()
    .mapNotNull { id -> catalog.providers.firstOrNull { it.id == id } }
    .filter { it.methods.isNotEmpty() }

private fun providerSelectionUiState(query: ProviderQueryState): ProviderSelectionUiState {
    val catalog = query.catalog
    return when {
        catalog != null -> ProviderSelectionUiState.Loaded(
            providers = matchingProviders(catalog),
            error = query.error,
            search = query.query.providerSearch,
            searching = query.querying,
        )
        query.error != null -> ProviderSelectionUiState.Failed(
            error = query.error,
            search = query.query.providerSearch,
            searching = query.querying,
        )
        else -> ProviderSelectionUiState.Loading(
            search = query.query.providerSearch,
            searching = query.querying,
        )
    }
}

class ProviderSelectionViewModel(session: ProviderModelsClient) : ViewModel() {
    private val queries = ProviderQueryCoordinator(session, R.string.provider_selection_error_load, viewModelScope)
    private val stateful: Stateful<ProviderSelectionUiState> = stateful(
        scope = viewModelScope,
        initial = providerSelectionUiState(queries.state.value),
        reduce = { query -> providerSelectionUiState(query) },
        combined = queries.state,
    )
    val state: StateFlow<ProviderSelectionUiState> = stateful.state

    fun setSearch(search: String) {
        queries.request(ProviderQuery(providerSearch = search))
    }

    suspend fun load(search: String = "") {
        queries.run(ProviderQuery(providerSearch = search))
        val latest = queries.state.value
        stateful.update { providerSelectionUiState(latest) }
    }
}
