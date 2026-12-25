package com.zoffl.android.bot.ui.settings.providerselection

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.android.bot.R
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.gateway.settings.ProviderQuery
import com.zoffl.android.bot.stateful.settings.ProviderModelsClient
import com.zoffl.android.bot.stateful.settings.canonicalCatalog
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.UiText
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.flatMap
import com.zoffl.android.bot.util.fold
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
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

data class ProviderSelectionRow(
    val id: String,
    val name: String,
    val status: String?,
)

sealed interface ProviderSelectionUiState {
    data object Loading : ProviderSelectionUiState
    data class Loaded(
        val providers: List<ProviderSelectionRow>,
        val searching: Boolean = false,
        val error: UiText? = null,
    ) : ProviderSelectionUiState
    data class Failed(val error: UiText) : ProviderSelectionUiState
}

private data class SelectionInternals(
    val search: String = "",
    val generation: Long = 1L,
    val canonicalCatalog: ProviderCatalog? = null,
    val ui: ProviderSelectionUiState = ProviderSelectionUiState.Loading,
)

private fun matchingProviderRows(catalog: ProviderCatalog): List<ProviderSelectionRow> =
    catalog.providerMatches.distinct()
        .mapNotNull { id -> catalog.providers.firstOrNull { it.id == id } }
        .filter { it.methods.isNotEmpty() }
        .map { provider ->
            ProviderSelectionRow(
                id = provider.id,
                name = provider.name,
                status = provider.status?.takeIf { it.isNotBlank() },
            )
        }

private fun hasQueryError(ui: ProviderSelectionUiState): Boolean = when (ui) {
    ProviderSelectionUiState.Loading -> false
    is ProviderSelectionUiState.Loaded -> ui.error != null
    is ProviderSelectionUiState.Failed -> true
}

private fun beginSearchState(existing: ProviderSelectionUiState): ProviderSelectionUiState = when (existing) {
    ProviderSelectionUiState.Loading, is ProviderSelectionUiState.Failed -> ProviderSelectionUiState.Loading
    is ProviderSelectionUiState.Loaded -> existing.copy(searching = true, error = null)
}

private fun applySearchResult(
    current: SelectionInternals,
    requestGeneration: Long,
    result: Result<ProviderCatalog, UiText>,
): SelectionInternals {
    if (current.generation != requestGeneration) return current
    val nextUi = when (result) {
        is Result.Success -> ProviderSelectionUiState.Loaded(providers = matchingProviderRows(result.value))
        is Result.Failure -> searchFailureState(current.ui, result.error)
    }
    return current.copy(ui = nextUi)
}

private fun searchFailureState(existing: ProviderSelectionUiState, error: UiText): ProviderSelectionUiState = when (existing) {
    is ProviderSelectionUiState.Loaded -> existing.copy(searching = false, error = error)
    ProviderSelectionUiState.Loading, is ProviderSelectionUiState.Failed -> ProviderSelectionUiState.Failed(error)
}

private fun clearSearching(current: SelectionInternals, requestGeneration: Long): SelectionInternals {
    if (current.generation != requestGeneration) return current
    return current.copy(ui = stopLoadedSearching(current.ui))
}

private fun stopLoadedSearching(ui: ProviderSelectionUiState): ProviderSelectionUiState =
    if (ui is ProviderSelectionUiState.Loaded) clearLoadedSearching(ui) else ui

private fun clearLoadedSearching(ui: ProviderSelectionUiState.Loaded): ProviderSelectionUiState.Loaded =
    if (ui.searching) ui.copy(searching = false) else ui

class ProviderSelectionViewModel(private val session: ProviderModelsClient) : ViewModel() {
    private val internals = MutableStateFlow(
        SelectionInternals(canonicalCatalog = session.state.value.canonicalCatalog()),
    )
    val state: StateFlow<ProviderSelectionUiState> = internals
        .map { it.ui }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, internals.value.ui)

    init {
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            session.state
                .map { it.canonicalCatalog() }
                .distinctUntilChanged()
                .collect { nextCatalog ->
                    internals.update { current ->
                        if (current.canonicalCatalog == nextCatalog) current
                        else current.copy(
                            canonicalCatalog = nextCatalog,
                            generation = current.generation + 1L,
                            ui = beginSearchState(current.ui),
                        )
                    }
                }
        }
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            var activeJob: Job? = null
            internals
                .map { it.generation to it.search }
                .distinctUntilChanged()
                .collect { (requestGeneration, search) ->
                    activeJob?.cancel()
                    activeJob = launch {
                        var settled = false
                        try {
                            val result = executeQuery(search)
                            currentCoroutineContext().ensureActive()
                            settled = true
                            internals.update { current -> applySearchResult(current, requestGeneration, result) }
                        } finally {
                            if (!settled) internals.update { current -> clearSearching(current, requestGeneration) }
                        }
                    }
                }
        }
    }

    fun setSearch(search: String) {
        internals.update { current ->
            if (current.search == search && !hasQueryError(current.ui)) current
            else current.copy(
                search = search,
                generation = current.generation + 1L,
                ui = beginSearchState(current.ui),
            )
        }
    }

    private suspend fun executeQuery(search: String): Result<ProviderCatalog, UiText> =
        captureResult({ it.message?.let(UiText::Literal) ?: UiText.Resource(R.string.provider_selection_error_load) }) {
            session.query(ProviderQuery(providerSearch = search)).fold(
                onSuccess = { Result.Success(it) },
                onFailure = { Result.Failure(UiText.Literal(it)) },
            )
        }.flatMap { it }
}
