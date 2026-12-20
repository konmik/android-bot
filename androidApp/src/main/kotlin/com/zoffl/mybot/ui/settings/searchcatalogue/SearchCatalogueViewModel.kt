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
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

data class SearchCatalogueRow(
    val id: String,
    val displayName: String,
    val summary: String,
)

sealed interface SearchCatalogueUiState {
    data class Loading(
        val rows: List<SearchCatalogueRow> = emptyList(),
        val providers: List<SearchEngine>? = null,
        val settingsReady: Boolean = false,
    ) : SearchCatalogueUiState

    data class Loaded(
        val rows: List<SearchCatalogueRow>,
        val providers: List<SearchEngine>,
        val settingsReady: Boolean = true,
    ) : SearchCatalogueUiState

    data class Failed(
        val message: String,
        val providers: List<SearchEngine>? = null,
        val settingsReady: Boolean = false,
    ) : SearchCatalogueUiState
}

val SearchCatalogueUiState.providers: List<SearchEngine>?
    get() = when (this) {
        is SearchCatalogueUiState.Loading -> providers
        is SearchCatalogueUiState.Loaded -> providers
        is SearchCatalogueUiState.Failed -> providers
    }

val SearchCatalogueUiState.settingsReady: Boolean
    get() = when (this) {
        is SearchCatalogueUiState.Loading -> settingsReady
        is SearchCatalogueUiState.Loaded -> settingsReady
        is SearchCatalogueUiState.Failed -> settingsReady
    }

private fun buildCatalogueState(current: SearchCatalogueUiState, search: SearchState): SearchCatalogueUiState {
    if (current is SearchCatalogueUiState.Failed) return current
    val providers = current.providers ?: return current
    val saved = when (search) {
        is Readiness.Ready -> searchEngineIds(search.state.settings)
        is Readiness.Partial -> search.state.settings?.let(::searchEngineIds)
        Readiness.Loading, Readiness.NotSetUp -> null
    } ?: return SearchCatalogueUiState.Loading(providers = providers, settingsReady = current.settingsReady)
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
    return if (current.settingsReady) SearchCatalogueUiState.Loaded(rows, providers)
    else SearchCatalogueUiState.Loading(rows = rows, providers = providers, settingsReady = false)
}

class SearchCatalogueViewModel(
    private val settings: StoredWebSearch,
    private val catalogue: SearchEngineCatalogue,
) : ViewModel() {
    private val stateful: Stateful<SearchCatalogueUiState> = stateful(
        scope = viewModelScope,
        initial = buildCatalogueState(SearchCatalogueUiState.Loading(), settings.state.value),
        reduce = { search -> buildCatalogueState(this, search) },
        combined = settings.state,
    )
    val state: StateFlow<SearchCatalogueUiState> = stateful.state

    init {
        viewModelScope.launch {
            val providers = captureResult("Could not load search engines.") { catalogue.load() }
                .flatMap { it }
                .getOrElse { error ->
                    stateful.update { SearchCatalogueUiState.Failed(error) }
                    return@launch
                }
            stateful.update {
                buildCatalogueState(SearchCatalogueUiState.Loading(providers = providers, settingsReady = false), settings.state.value)
            }
            val result = captureResult("Could not load search engines.") { settings.load() }.flatMap { it }
            currentCoroutineContext().ensureActive()
            if (result is Result.Failure) {
                stateful.update { SearchCatalogueUiState.Failed("Could not load search engines.") }
            } else {
                val search = settings.state.value
                stateful.update {
                    buildCatalogueState(SearchCatalogueUiState.Loading(providers = providers, settingsReady = true), search)
                }
            }
        }
    }
}
