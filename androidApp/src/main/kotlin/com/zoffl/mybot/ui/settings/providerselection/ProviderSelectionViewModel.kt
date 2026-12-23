package com.zoffl.mybot.ui.settings.providerselection

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.R
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderQuery
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.canonicalCatalog
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.UiText
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.fold
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch

data class ProviderSelectionRow(
    val id: String,
    val name: String,
    val status: String?,
)

sealed interface ProviderSelectionContent {
    data object Loading : ProviderSelectionContent
    data class Loaded(
        val providers: List<ProviderSelectionRow>,
        val searching: Boolean = false,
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
    val generation: Long = 0L,
    val content: ProviderSelectionContent = ProviderSelectionContent.Loading,
)

private fun projectSelectionState(internals: SelectionInternals): ProviderSelectionUiState =
    ProviderSelectionUiState(search = internals.search, content = internals.content)

@OptIn(ExperimentalForInheritanceCoroutinesApi::class)
private class DerivedProviderSelectionStateFlow(
    private val source: StateFlow<SelectionInternals>,
) : StateFlow<ProviderSelectionUiState> {
    override val value: ProviderSelectionUiState
        get() = projectSelectionState(source.value)

    override val replayCache: List<ProviderSelectionUiState>
        get() = listOf(value)

    override suspend fun collect(collector: FlowCollector<ProviderSelectionUiState>): Nothing {
        source.map(::projectSelectionState).distinctUntilChanged().collect(collector)
        awaitCancellation()
    }
}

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

private fun hasQueryError(content: ProviderSelectionContent): Boolean = when (content) {
    ProviderSelectionContent.Loading -> false
    is ProviderSelectionContent.Loaded -> content.error != null
    is ProviderSelectionContent.Failed -> true
}

private fun beginSearchContent(existing: ProviderSelectionContent): ProviderSelectionContent = when (existing) {
    ProviderSelectionContent.Loading, is ProviderSelectionContent.Failed -> ProviderSelectionContent.Loading
    is ProviderSelectionContent.Loaded -> existing.copy(searching = true, error = null)
}

private fun applySearchResult(
    current: SelectionInternals,
    requestGeneration: Long,
    result: Result<ProviderCatalog, UiText>,
): SelectionInternals {
    if (current.generation != requestGeneration) return current
    val content = when (result) {
        is Result.Success -> ProviderSelectionContent.Loaded(providers = matchingProviderRows(result.value))
        is Result.Failure -> when (val existing = current.content) {
            is ProviderSelectionContent.Loaded -> existing.copy(searching = false, error = result.error)
            ProviderSelectionContent.Loading, is ProviderSelectionContent.Failed ->
                ProviderSelectionContent.Failed(result.error)
        }
    }
    return current.copy(content = content)
}

class ProviderSelectionViewModel(private val session: ProviderModelsClient) : ViewModel() {
    private val jobLock = Any()
    private var activeJob: Job? = null
    private val internals = MutableStateFlow(SelectionInternals())
    val state: StateFlow<ProviderSelectionUiState> = DerivedProviderSelectionStateFlow(internals)

    init {
        val initialCatalog = session.state.value.canonicalCatalog()
        startReload()
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            var lastCatalog = initialCatalog
            session.state.collect { providerState ->
                val nextCatalog = providerState.canonicalCatalog()
                if (nextCatalog != lastCatalog) {
                    lastCatalog = nextCatalog
                    startReload()
                }
            }
        }
    }

    fun setSearch(search: String) {
        val previous = internals.getAndUpdate { current ->
            if (current.search == search && !hasQueryError(current.content)) current
            else SelectionInternals(
                search = search,
                generation = current.generation + 1L,
                content = beginSearchContent(current.content),
            )
        }
        if (previous.search == search && !hasQueryError(previous.content)) return
        launchQuery(search, previous.generation + 1L)
    }

    private fun startReload() {
        val next = internals.updateAndGet { current ->
            SelectionInternals(
                search = current.search,
                generation = current.generation + 1L,
                content = beginSearchContent(current.content),
            )
        }
        launchQuery(next.search, next.generation)
    }

    private fun launchQuery(search: String, requestGeneration: Long) {
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            val result = executeQuery(search)
            currentCoroutineContext().ensureActive()
            internals.update { current -> applySearchResult(current, requestGeneration, result) }
        }
        val replaced = synchronized(jobLock) {
            if (internals.value.generation == requestGeneration) {
                val existing = activeJob
                activeJob = job
                existing
            } else {
                job
            }
        }
        replaced?.cancel()
        if (replaced !== job) job.start()
    }

    private suspend fun executeQuery(search: String): Result<ProviderCatalog, UiText> =
        captureResult({ it.message?.let(UiText::Literal) ?: UiText.Resource(R.string.provider_selection_error_load) }) {
            session.query(ProviderQuery(providerSearch = search)).fold(
                onSuccess = { Result.Success(it) },
                onFailure = { Result.Failure(UiText.Literal(it)) },
            )
        }.flatMap { it }
}
