package com.zoffl.android.bot.ui.settings.providerselection

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.android.bot.R
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.gateway.settings.ProviderQuery
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.stateful.settings.ProviderModelsClient
import com.zoffl.android.bot.stateful.settings.ProviderState
import com.zoffl.android.bot.stateful.settings.canonicalCatalog
import com.zoffl.android.bot.stateful.settings.isCatalogRefreshing
import com.zoffl.android.bot.util.LatestJobRunner
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.UiText
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.flatMap
import com.zoffl.android.bot.util.fold
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch

data class ProviderSelectionRow(
    val id: String,
    val name: String,
    val status: String?,
)

enum class ProviderSelectionLoading {
    Searching,
    Refreshing,
}

sealed interface ProviderSelectionContent {
    data object Loading : ProviderSelectionContent
    data class Loaded(
        val providers: List<ProviderSelectionRow>,
        val loading: ProviderSelectionLoading? = null,
        val error: UiText? = null,
    ) : ProviderSelectionContent
    data class Failed(val error: UiText) : ProviderSelectionContent
}

data class ProviderSelectionUiState(
    val search: String = "",
    val content: ProviderSelectionContent = ProviderSelectionContent.Loading,
)

private data class SelectionInternals(
    val search: String = "",
    val generation: Long = 1L,
    val rows: List<ProviderSelectionRow>? = null,
    val queryCanonical: ProviderCatalog? = null,
    val searching: Boolean = true,
    val error: UiText? = null,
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

private fun resolveSelectionLoading(
    searching: Boolean,
    refreshing: Boolean,
): ProviderSelectionLoading? = when {
    searching -> ProviderSelectionLoading.Searching
    refreshing -> ProviderSelectionLoading.Refreshing
    else -> null
}

private fun projectSelectionContent(
    internals: SelectionInternals,
    providerState: ProviderState,
): ProviderSelectionContent {
    if (providerState is Readiness.NotSetUp) {
        return ProviderSelectionContent.Failed(UiText.Resource(R.string.provider_selection_error_load))
    }
    val rows = internals.rows
    return if (rows != null) projectLoadedSelection(rows, internals, providerState) else projectUnloadedSelection(internals)
}

private fun projectLoadedSelection(
    rows: List<ProviderSelectionRow>,
    internals: SelectionInternals,
    providerState: ProviderState,
): ProviderSelectionContent.Loaded {
    val searching = internals.searching || internals.queryCanonical != providerState.canonicalCatalog()
    val loading = resolveSelectionLoading(searching, providerState.isCatalogRefreshing())
    return ProviderSelectionContent.Loaded(providers = rows, loading = loading, error = internals.error)
}

private fun projectUnloadedSelection(internals: SelectionInternals): ProviderSelectionContent {
    val error = internals.error
    return if (error != null) ProviderSelectionContent.Failed(error) else ProviderSelectionContent.Loading
}

private fun projectSelectionState(
    internals: SelectionInternals,
    providerState: ProviderState,
): ProviderSelectionUiState = ProviderSelectionUiState(
    search = internals.search,
    content = projectSelectionContent(internals, providerState),
)

private fun applySearchResult(
    current: SelectionInternals,
    requestGeneration: Long,
    canonical: ProviderCatalog?,
    result: Result<ProviderCatalog, UiText>,
): SelectionInternals {
    if (current.generation != requestGeneration) return current
    return when (result) {
        is Result.Success -> current.copy(
            rows = matchingProviderRows(result.value),
            queryCanonical = canonical,
            searching = false,
            error = null,
        )
        is Result.Failure -> current.copy(searching = false, error = result.error)
    }
}

private fun clearSearching(current: SelectionInternals, requestGeneration: Long): SelectionInternals =
    if (current.generation == requestGeneration) stopSearching(current) else current

private fun stopSearching(current: SelectionInternals): SelectionInternals =
    if (current.searching) current.copy(searching = false) else current

private fun shouldRunSearch(current: SelectionInternals, search: String): Boolean =
    current.search != search || current.error != null

private fun beginSearch(current: SelectionInternals, search: String): SelectionInternals =
    if (!shouldRunSearch(current, search)) current
    else current.copy(
        search = search,
        generation = current.generation + 1L,
        searching = true,
        error = null,
    )

class ProviderSelectionViewModel(private val session: ProviderModelsClient) : ViewModel() {
    private val internals = MutableStateFlow(SelectionInternals())
    private val queryRunner = LatestJobRunner(viewModelScope)
    val state: StateFlow<ProviderSelectionUiState> = combine(internals, session.state, ::projectSelectionState)
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, projectSelectionState(internals.value, session.state.value))

    init {
        launchQuery(internals.value.generation, internals.value.search, session.state.value.canonicalCatalog())
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            session.state
                .map { it.canonicalCatalog() }
                .distinctUntilChanged()
                .drop(1)
                .collect { nextCanonical ->
                    val updated = internals.updateAndGet { current ->
                        current.copy(generation = current.generation + 1L, searching = true, error = null)
                    }
                    launchQuery(updated.generation, updated.search, nextCanonical)
                }
        }
    }

    fun setSearch(search: String) {
        val previous = internals.getAndUpdate { current -> beginSearch(current, search) }
        if (shouldRunSearch(previous, search)) {
            launchQuery(previous.generation + 1L, search, session.state.value.canonicalCatalog())
        }
    }

    private fun launchQuery(generation: Long, search: String, canonical: ProviderCatalog?) {
        queryRunner.launch {
            try {
                val result = executeQuery(search)
                currentCoroutineContext().ensureActive()
                if (result is Result.Failure || session.state.value !is Readiness.NotSetUp) {
                    internals.update { current -> applySearchResult(current, generation, canonical, result) }
                }
            } catch (cancelled: CancellationException) {
                internals.update { current -> clearSearching(current, generation) }
                throw cancelled
            }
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
