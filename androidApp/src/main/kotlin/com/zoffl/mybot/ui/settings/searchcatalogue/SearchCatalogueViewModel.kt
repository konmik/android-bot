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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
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

private data class SearchCatalogueProgress(
    val catalogue: CatalogueLoad = CatalogueLoad.Loading,
    val refreshingSettings: Boolean = true,
    val settingsLoadFailed: Boolean = false,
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
): List<SearchCatalogueRow> {
    val rows = ArrayList<SearchCatalogueRow>()
    for (engine in providers) {
        if (engine.id !in saved) {
            rows.add(SearchCatalogueRow(engine.id, engine.displayName, catalogueSummaryRes(engine)))
        }
    }
    return rows
}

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

private fun projectCatalogueState(
    progress: SearchCatalogueProgress,
    search: SearchState,
): SearchCatalogueUiState = when (val loaded = progress.catalogue) {
    is CatalogueLoad.Failed -> SearchCatalogueUiState.Failed(loaded.error)
    CatalogueLoad.Loading -> SearchCatalogueUiState.Loading()
    is CatalogueLoad.Loaded -> {
        val saved = savedSearchEngineIds(search)
        when {
            progress.refreshingSettings -> SearchCatalogueUiState.Loading(
                rows = if (saved != null) availableCatalogueRows(loaded.providers, saved) else emptyList(),
            )
            saved != null -> SearchCatalogueUiState.Loaded(availableCatalogueRows(loaded.providers, saved))
            isSettingsUnavailable(search) || progress.settingsLoadFailed ->
                SearchCatalogueUiState.Failed(UiText.Resource(R.string.search_catalogue_error_load))
            else -> SearchCatalogueUiState.Loading()
        }
    }
}

class SearchCatalogueViewModel(
    private val settings: StoredWebSearch,
    private val catalogue: SearchEngineCatalogue,
) : ViewModel() {
    private val progress = MutableStateFlow(SearchCatalogueProgress())
    private val stateful: Stateful<SearchCatalogueUiState> = stateful(
        scope = viewModelScope,
        initial = projectCatalogueState(progress.value, settings.state.value),
        reduce = { (loadProgress, search) -> projectCatalogueState(loadProgress, search) },
        combined = combine(progress, settings.state, ::Pair),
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
                    currentCoroutineContext().ensureActive()
                    progress.update { it.copy(catalogue = CatalogueLoad.Failed(error), refreshingSettings = false) }
                    return@launch
                }
            currentCoroutineContext().ensureActive()
            progress.update { it.copy(catalogue = CatalogueLoad.Loaded(providers)) }
            val result = captureResult({ UiText.Resource(R.string.search_catalogue_error_load) }) {
                settings.load().fold(
                    onSuccess = { Result.Success(it) },
                    onFailure = { Result.Failure(UiText.Literal(it)) },
                )
            }.flatMap { it }
            currentCoroutineContext().ensureActive()
            progress.update {
                it.copy(
                    refreshingSettings = false,
                    settingsLoadFailed = result is Result.Failure,
                )
            }
        }
    }
}
