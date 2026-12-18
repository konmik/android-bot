package com.zoffl.mybot.ui.settings.providerselection

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.gateway.settings.ModelProvider
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderQuery
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.ProviderState
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.stateful
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch

sealed interface ProviderSelectionUiState {
    data class Loading(val search: String = "", val searching: Boolean = false) : ProviderSelectionUiState

    data class Loaded(
        val providers: List<ModelProvider>,
        val error: String? = null,
        val search: String = "",
        val searching: Boolean = false,
    ) : ProviderSelectionUiState

    data class Failed(
        val error: String,
        val search: String = "",
        val searching: Boolean = false,
    ) : ProviderSelectionUiState
}

private data class ProviderSearchRequest(
    val search: String = "",
    val generation: Long = 0L,
    val autoRun: Boolean = false,
    val searching: Boolean = false,
)

private object UnsetProviderCanonical

private class ProviderSearchCoordinator {
    private val mutableState = MutableStateFlow(ProviderSearchRequest())
    val state: StateFlow<ProviderSearchRequest> = mutableState.asStateFlow()

    fun requestFromUi(search: String) {
        mutableState.update { current ->
            if (current.search == search) current
            else ProviderSearchRequest(
                search = search,
                generation = current.generation + 1L,
                autoRun = true,
                searching = true,
            )
        }
    }

    fun beginDirect(search: String): ProviderSearchRequest = mutableState.updateAndGet { current ->
        ProviderSearchRequest(
            search = search,
            generation = current.generation + 1L,
            autoRun = false,
            searching = true,
        )
    }

    fun beginReload(): ProviderSearchRequest = mutableState.updateAndGet { current ->
        current.copy(generation = current.generation + 1L, autoRun = false, searching = true)
    }

    fun claimAutoRun(generation: Long): ProviderSearchRequest? {
        val previous = mutableState.getAndUpdate { current ->
            if (current.generation == generation && current.autoRun) current.copy(autoRun = false)
            else current
        }
        return if (previous.generation == generation && previous.autoRun) previous.copy(autoRun = false) else null
    }

    fun finish(generation: Long): Boolean {
        val previous = mutableState.getAndUpdate { current ->
            if (current.generation == generation) current.copy(searching = false) else current
        }
        return previous.generation == generation
    }
}

private fun canonicalCatalog(source: ProviderState): ProviderCatalog? = when (source) {
    is Readiness.Ready -> source.state.catalog
    is Readiness.Partial -> source.state.catalog
    Readiness.Loading, Readiness.NotSetUp -> null
}?.copy(refreshing = false, refreshError = null, modelEffort = null, connectedDraftId = null)

private fun ProviderSelectionUiState.withSearch(search: String, searching: Boolean): ProviderSelectionUiState = when (this) {
    is ProviderSelectionUiState.Loading -> copy(search = search, searching = searching)
    is ProviderSelectionUiState.Loaded -> copy(search = search, searching = searching)
    is ProviderSelectionUiState.Failed -> copy(search = search, searching = searching)
}

private fun ProviderSelectionUiState.withSearching(searching: Boolean): ProviderSelectionUiState = when (this) {
    is ProviderSelectionUiState.Loading -> copy(searching = searching)
    is ProviderSelectionUiState.Loaded -> copy(searching = searching)
    is ProviderSelectionUiState.Failed -> copy(searching = searching)
}

class ProviderSelectionViewModel(private val session: ProviderModelsClient) : ViewModel() {
    private val coordinator = ProviderSearchCoordinator()
    private val stateful: Stateful<ProviderSelectionUiState> = stateful(
        scope = viewModelScope,
        initial = ProviderSelectionUiState.Loading(),
        reduce = { this },
        combined = emptyFlow<Unit>(),
    )
    val state: StateFlow<ProviderSelectionUiState> = stateful.state

    init {
        viewModelScope.launch {
            val loadScope = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext[Job]))
            var lastCanonical: Any? = UnsetProviderCanonical
            combine(
                session.state.map(::canonicalCatalog).distinctUntilChanged(),
                coordinator.state,
            ) { canonical, filter -> canonical to filter }.collect { (canonical, filter) ->
                if (canonical != lastCanonical) {
                    lastCanonical = canonical
                    loadScope.coroutineContext.cancelChildren()
                    val reload = coordinator.beginReload()
                    loadScope.launch { executeLoad(reload) }
                } else if (filter.autoRun) {
                    val claimed = coordinator.claimAutoRun(filter.generation) ?: return@collect
                    loadScope.coroutineContext.cancelChildren()
                    loadScope.launch { executeLoad(claimed) }
                }
            }
        }
    }

    fun setSearch(search: String) {
        coordinator.requestFromUi(search)
    }

    suspend fun load(search: String = "") {
        val request = coordinator.beginDirect(search)
        executeLoad(request)
    }

    private suspend fun executeLoad(request: ProviderSearchRequest) {
        stateful.update { withSearch(search = request.search, searching = true) }
        var published = false
        try {
            val result = captureResult({ it.message ?: "Could not load provider settings." }) {
                session.query(ProviderQuery(providerSearch = request.search))
            }.flatMap { it }
            currentCoroutineContext().ensureActive()
            if (!coordinator.finish(request.generation)) return
            published = true
            stateful.update {
                when (result) {
                    is Result.Success -> ProviderSelectionUiState.Loaded(
                        providers = matchingProviders(result.value),
                        search = request.search,
                        searching = false,
                    )
                    is Result.Failure -> when (this) {
                        is ProviderSelectionUiState.Loaded -> copy(error = result.error, searching = false)
                        is ProviderSelectionUiState.Loading, is ProviderSelectionUiState.Failed -> ProviderSelectionUiState.Failed(
                            error = result.error,
                            search = request.search,
                            searching = false,
                        )
                    }
                }
            }
        } finally {
            if (!published && coordinator.finish(request.generation)) {
                stateful.update { withSearching(searching = false) }
            }
        }
    }
}

private fun matchingProviders(catalog: ProviderCatalog): List<ModelProvider> = catalog.providerMatches.distinct()
    .mapNotNull { id -> catalog.providers.firstOrNull { it.id == id } }
    .filter { it.methods.isNotEmpty() }
