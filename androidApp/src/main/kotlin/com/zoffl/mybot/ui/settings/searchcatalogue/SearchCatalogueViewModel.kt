package com.zoffl.mybot.ui.settings.searchcatalogue

import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.R
import com.zoffl.mybot.gateway.search.SearchEngine
import com.zoffl.mybot.gateway.search.SearchEngineCatalogue
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.search.SearchSetupState
import com.zoffl.mybot.stateful.search.SearchState
import com.zoffl.mybot.stateful.search.StoredWebSearch
import com.zoffl.mybot.stateful.search.searchEngineIds
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.UiText
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.fold
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.stateful
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

data class SearchCatalogueRow(
    val id: String,
    val displayName: String,
    @StringRes val summaryRes: Int,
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
        val message: UiText,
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

private fun savedSearchEngineIds(search: SearchState): Set<String>? = when (search) {
    is Readiness.Ready -> searchEngineIds(search.state.settings)
    is Readiness.Partial -> (search.state as? SearchSetupState.NeedsDefault)?.settings?.let(::searchEngineIds)
    else -> null
}

@StringRes
private fun catalogueSummaryRes(engine: SearchEngine): Int = when {
    engine.requiresKey -> R.string.search_engine_description_key_required
    engine.hasApiKey -> R.string.search_engine_description_key_optional
    else -> R.string.search_engine_description_no_key
}

private fun availableCatalogueRows(
    providers: List<SearchEngine>,
    saved: Set<String>,
): List<SearchCatalogueRow> {
    val rows = ArrayList<SearchCatalogueRow>()
    for (engine in providers) {
        if (engine.id !in saved) {
            rows.add(SearchCatalogueRow(engine.id, engine.displayName, catalogueSummaryRes(engine)))
        }
    }
    return rows
}

private fun loadedOrLoadingCatalogue(
    rows: List<SearchCatalogueRow>,
    providers: List<SearchEngine>,
    settingsReady: Boolean,
): SearchCatalogueUiState = if (settingsReady) {
    SearchCatalogueUiState.Loaded(rows, providers)
} else {
    SearchCatalogueUiState.Loading(rows = rows, providers = providers, settingsReady = false)
}

private fun buildCatalogueState(current: SearchCatalogueUiState, search: SearchState): SearchCatalogueUiState {
    if (current is SearchCatalogueUiState.Failed) return current
    val providers = current.providers ?: return current
    val saved = savedSearchEngineIds(search)
        ?: return SearchCatalogueUiState.Loading(providers = providers, settingsReady = current.settingsReady)
    return loadedOrLoadingCatalogue(availableCatalogueRows(providers, saved), providers, current.settingsReady)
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
            val providers = captureResult({ UiText.Resource(R.string.search_catalogue_error_load) }) {
                catalogue.load().fold(
                    onSuccess = { Result.Success(it) },
                    onFailure = { Result.Failure(UiText.Literal(it)) },
                )
            }
                .flatMap { it }
                .getOrElse { error ->
                    stateful.update { SearchCatalogueUiState.Failed(error) }
                    return@launch
                }
            stateful.update {
                buildCatalogueState(SearchCatalogueUiState.Loading(providers = providers, settingsReady = false), settings.state.value)
            }
            val result = captureResult({ UiText.Resource(R.string.search_catalogue_error_load) }) {
                settings.load().fold(
                    onSuccess = { Result.Success(it) },
                    onFailure = { Result.Failure(UiText.Literal(it)) },
                )
            }.flatMap { it }
            currentCoroutineContext().ensureActive()
            if (result is Result.Failure) {
                stateful.update { SearchCatalogueUiState.Failed(UiText.Resource(R.string.search_catalogue_error_load)) }
            } else {
                val search = settings.state.value
                stateful.update {
                    buildCatalogueState(SearchCatalogueUiState.Loading(providers = providers, settingsReady = true), search)
                }
            }
        }
    }
}
