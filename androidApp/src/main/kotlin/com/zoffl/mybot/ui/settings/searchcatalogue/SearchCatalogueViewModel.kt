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
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.getOrElse
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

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

private fun buildCatalogueState(providers: List<SearchEngine>?, loadError: String?, search: SearchState): SearchCatalogueUiState {
    if (loadError != null) return SearchCatalogueUiState.Failed(loadError)
    if (providers == null) return SearchCatalogueUiState.Loading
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
    private val mutableState = MutableStateFlow<SearchCatalogueUiState>(SearchCatalogueUiState.Loading)
    val state: StateFlow<SearchCatalogueUiState> = mutableState.asStateFlow()
    @Volatile private var loadedProviders: List<SearchEngine>? = null
    @Volatile private var loadError: String? = null

    init {
        viewModelScope.launch {
            settings.state.collect { search ->
                mutableState.update { buildCatalogueState(loadedProviders, loadError, search) }
            }
        }
        viewModelScope.launch {
            val providers = captureResult("Could not load search engines.") { catalogue.load() }
                .flatMap { it }
                .getOrElse { error ->
                    loadError = error
                    mutableState.update { SearchCatalogueUiState.Failed(error) }
                    return@launch
                }
            val result = captureResult("Could not load search engines.") { settings.load() }.flatMap { it }
            currentCoroutineContext().ensureActive()
            loadedProviders = providers
            if (result is Result.Failure) {
                loadError = "Could not load search engines."
                mutableState.update { SearchCatalogueUiState.Failed("Could not load search engines.") }
            } else {
                mutableState.update { buildCatalogueState(providers, null, settings.state.value) }
            }
        }
    }
}
