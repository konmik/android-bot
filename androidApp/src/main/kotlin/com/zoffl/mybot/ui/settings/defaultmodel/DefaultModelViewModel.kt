package com.zoffl.mybot.ui.settings.defaultmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.R
import com.zoffl.mybot.gateway.settings.ModelRef
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderQuery
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.ProviderState
import com.zoffl.mybot.stateful.settings.catalog
import com.zoffl.mybot.ui.settings.components.ProviderQueryCoordinator
import com.zoffl.mybot.ui.settings.components.ProviderQueryState
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.UiText
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.stateful
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

sealed interface DefaultModelUiState {
    data object Loading : DefaultModelUiState

    data class Loaded(
        val catalog: ProviderCatalog,
        val error: UiText? = null,
        val search: String = "",
        val scope: String? = null,
        val querying: Boolean = false,
    ) : DefaultModelUiState

    data class Failed(val error: UiText) : DefaultModelUiState
}

private fun ProviderCatalog.withCanonical(canonical: ProviderCatalog?): ProviderCatalog = if (canonical == null) this else copy(
    providers = canonical.providers,
    displayModels = canonical.displayModels,
    defaultModel = canonical.defaultModel,
    refreshing = canonical.refreshing,
    refreshError = canonical.refreshError,
    selectionError = canonical.selectionError,
)

private fun defaultModelUiState(provider: ProviderState, query: ProviderQueryState): DefaultModelUiState {
    val catalog = query.catalog
    return when {
        catalog != null -> DefaultModelUiState.Loaded(
            catalog = catalog.withCanonical(provider.catalog()),
            error = query.error,
            search = query.query.modelSearch,
            scope = query.query.scope,
            querying = query.querying,
        )
        query.error != null -> DefaultModelUiState.Failed(query.error)
        else -> DefaultModelUiState.Loading
    }
}

class DefaultModelViewModel(private val session: ProviderModelsClient) : ViewModel() {
    private val queries = ProviderQueryCoordinator(session, R.string.default_model_error_load, viewModelScope)
    private val stateful: Stateful<DefaultModelUiState> = stateful(
        scope = viewModelScope,
        initial = defaultModelUiState(session.state.value, queries.state.value),
        reduce = { (provider, query) -> defaultModelUiState(provider, query) },
        combined = combine(session.state, queries.state, ::Pair),
    )
    val state: StateFlow<DefaultModelUiState> = stateful.state

    init {
        viewModelScope.launch {
            session.refresh().handleFailure { error -> queries.recordError(error) }
        }
    }

    fun setQuery(search: String, scope: String?) {
        queries.request(ProviderQuery(modelSearch = search, scope = scope))
    }

    suspend fun query(search: String = "", scope: String? = null) {
        queries.run(ProviderQuery(modelSearch = search, scope = scope))
        val provider = session.state.value
        val latest = queries.state.value
        stateful.update { defaultModelUiState(provider, latest) }
    }

    suspend fun select(model: ModelRef): Result<Unit, String> = session.setDefault(model)
}
