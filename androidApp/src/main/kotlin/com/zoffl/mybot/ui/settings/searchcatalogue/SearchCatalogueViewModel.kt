package com.zoffl.mybot.ui.settings.searchcatalogue

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.gateway.search.SearchEngine
import com.zoffl.mybot.gateway.search.SearchEngineCatalogue
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.search.SearchState
import com.zoffl.mybot.stateful.search.StoredWebSearch
import com.zoffl.mybot.stateful.search.searchEngineIds
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.stateful
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map

data class SearchCatalogueRow(
    val id: String,
    val displayName: String,
    val summary: String,
)

sealed interface SearchCatalogueUiState {
    data object Loading : SearchCatalogueUiState
    data class Loaded(val rows: List<SearchCatalogueRow>) : SearchCatalogueUiState
    data class Failed(val message: String) : SearchCatalogueUiState
}

private fun buildCatalogueState(providers: List<SearchEngine>, search: SearchState): SearchCatalogueUiState {
    val saved = when (search) {
        is Readiness.Ready -> searchEngineIds(search.state.settings)
        is Readiness.Partial -> search.state.settings?.let(::searchEngineIds)
        Readiness.Loading, Readiness.NotSetUp -> null
    } ?: return SearchCatalogueUiState.Loading
    val rows = providers.filter { it.id !in saved }.map { engine ->
        SearchCatalogueRow(
            id = engine.id,
            displayName = engine.displayName,
            summary = when {
                engine.requiresKey -> "API key required"
                engine.hasApiKey -> "API key optional"
                else -> "No API key needed"
            },
        )
    }
    return SearchCatalogueUiState.Loaded(rows)
}

class SearchCatalogueViewModel(
    private val settings: StoredWebSearch,
    private val catalogue: SearchEngineCatalogue,
) : ViewModel() {
    private val stateful: Stateful<SearchCatalogueUiState> = stateful(
        scope = viewModelScope,
        initial = SearchCatalogueUiState.Loading,
        reduce = { it },
        combined = loadCatalogue(),
    )
    val state: StateFlow<SearchCatalogueUiState> = stateful.state

    private fun loadCatalogue(): Flow<SearchCatalogueUiState> = flow {
        val providers = captureResult("Could not load search engines.") { catalogue.load() }
            .flatMap { it }
            .getOrElse { error ->
                emit(SearchCatalogueUiState.Failed(error))
                return@flow
            }
        val result = captureResult("Could not load search engines.") { settings.load() }.flatMap { it }
        currentCoroutineContext().ensureActive()
        if (result is Result.Failure) {
            emit(SearchCatalogueUiState.Failed("Could not load search engines."))
        } else {
            emitAll(settings.state.map { search -> buildCatalogueState(providers, search) })
        }
    }
}
