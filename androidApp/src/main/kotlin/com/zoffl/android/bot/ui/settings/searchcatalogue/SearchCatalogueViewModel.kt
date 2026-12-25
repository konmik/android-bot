package com.zoffl.android.bot.ui.settings.searchcatalogue

import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.android.bot.R
import com.zoffl.android.bot.gateway.search.SearchEngine
import com.zoffl.android.bot.gateway.search.SearchEngineCatalogue
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.stateful.search.SearchSetupState
import com.zoffl.android.bot.stateful.search.SearchState
import com.zoffl.android.bot.stateful.search.StoredWebSearch
import com.zoffl.android.bot.stateful.search.searchEngineIds
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.UiText
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.flatMap
import com.zoffl.android.bot.util.fold
import com.zoffl.android.bot.util.getOrElse
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class SearchCatalogueRow(
    val id: String,
    val displayName: String,
    @StringRes val summaryRes: Int,
)

sealed interface SearchCatalogueUiState {
    data class Loading(val rows: List<SearchCatalogueRow> = emptyList()) : SearchCatalogueUiState
    data class Loaded(val rows: List<SearchCatalogueRow>) : SearchCatalogueUiState
    data class Failed(val message: UiText) : SearchCatalogueUiState
}

private sealed interface CatalogueLoad {
    data object Loading : CatalogueLoad
    data class Loaded(val providers: List<SearchEngine>) : CatalogueLoad
    data class Failed(val error: UiText) : CatalogueLoad
}

private data class SearchCatalogueInternals(
    val catalogue: CatalogueLoad = CatalogueLoad.Loading,
    val refreshingSettings: Boolean = true,
    val settingsLoadFailed: Boolean = false,
    val search: SearchState = Readiness.Loading,
)

@StringRes
private fun catalogueSummaryRes(engine: SearchEngine): Int = when {
    engine.requiresKey -> R.string.search_engine_description_key_required
    engine.hasApiKey -> R.string.search_engine_description_key_optional
    else -> R.string.search_engine_description_no_key
}

private fun availableCatalogueRows(
    providers: List<SearchEngine>,
    saved: Set<String>,
): List<SearchCatalogueRow> = providers
    .filter { it.id !in saved }
    .map { SearchCatalogueRow(it.id, it.displayName, catalogueSummaryRes(it)) }

private fun savedSearchEngineIds(search: SearchState): Set<String>? = when (search) {
    Readiness.Loading -> null
    Readiness.NotSetUp -> emptySet()
    is Readiness.Ready -> searchEngineIds(search.state.settings)
    is Readiness.Partial -> when (val partial = search.state) {
        is SearchSetupState.NeedsDefault -> searchEngineIds(partial.settings)
        is SearchSetupState.Failed -> null
    }
}

private fun isSettingsUnavailable(search: SearchState): Boolean =
    search is Readiness.Partial && search.state is SearchSetupState.Failed

private fun projectCatalogueState(internals: SearchCatalogueInternals): SearchCatalogueUiState = when (val loaded = internals.catalogue) {
    is CatalogueLoad.Failed -> SearchCatalogueUiState.Failed(loaded.error)
    CatalogueLoad.Loading -> SearchCatalogueUiState.Loading()
    is CatalogueLoad.Loaded -> projectLoadedCatalogue(loaded.providers, internals)
}

private fun projectLoadedCatalogue(
    providers: List<SearchEngine>,
    internals: SearchCatalogueInternals,
): SearchCatalogueUiState {
    val saved = savedSearchEngineIds(internals.search)
    if (internals.refreshingSettings) {
        return SearchCatalogueUiState.Loading(rows = if (saved != null) availableCatalogueRows(providers, saved) else emptyList())
    }
    if (saved != null) return SearchCatalogueUiState.Loaded(availableCatalogueRows(providers, saved))
    return unloadedCatalogueState(internals)
}

private fun unloadedCatalogueState(internals: SearchCatalogueInternals): SearchCatalogueUiState =
    if (isSettingsUnavailable(internals.search) || internals.settingsLoadFailed) {
        SearchCatalogueUiState.Failed(UiText.Resource(R.string.search_catalogue_error_load))
    } else {
        SearchCatalogueUiState.Loading()
    }

class SearchCatalogueViewModel(
    private val settings: StoredWebSearch,
    private val catalogue: SearchEngineCatalogue,
) : ViewModel() {
    private val internals = MutableStateFlow(SearchCatalogueInternals(search = settings.state.value))
    val state: StateFlow<SearchCatalogueUiState> = internals
        .map(::projectCatalogueState)
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, projectCatalogueState(internals.value))

    init {
        viewModelScope.launch {
            settings.state.collect { search ->
                internals.update { it.copy(search = search) }
            }
        }
        viewModelScope.launch {
            val providers = captureResult({ UiText.Resource(R.string.search_catalogue_error_load) }) {
                catalogue.load().fold(
                    onSuccess = { Result.Success(it) },
                    onFailure = { Result.Failure(UiText.Literal(it)) },
                )
            }
                .flatMap { it }
                .getOrElse { error ->
                    currentCoroutineContext().ensureActive()
                    internals.update { it.copy(catalogue = CatalogueLoad.Failed(error), refreshingSettings = false) }
                    return@launch
                }
            currentCoroutineContext().ensureActive()
            internals.update { it.copy(catalogue = CatalogueLoad.Loaded(providers)) }
            val settingsLoadFailed = captureResult({ true }) { settings.load() is Result.Failure }.getOrElse { true }
            currentCoroutineContext().ensureActive()
            internals.update {
                it.copy(
                    refreshingSettings = false,
                    settingsLoadFailed = settingsLoadFailed,
                )
            }
        }
    }
}
