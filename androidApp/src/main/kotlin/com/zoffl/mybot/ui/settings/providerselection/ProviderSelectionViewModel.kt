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
import java.util.UUID
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

sealed interface ProviderSelectionUiState {
    val queryId: String?
    val search: String
    val canonical: ProviderCatalog?
    val searching: Boolean

    data class Loading(
        override val queryId: String? = null,
        override val search: String = "",
        override val canonical: ProviderCatalog? = null,
        override val searching: Boolean = false,
    ) : ProviderSelectionUiState

    data class Loaded(
        val providers: List<ModelProvider>,
        val error: String? = null,
        override val queryId: String? = null,
        override val search: String = "",
        override val canonical: ProviderCatalog? = null,
        override val searching: Boolean = false,
    ) : ProviderSelectionUiState

    data class Failed(
        val error: String,
        override val queryId: String? = null,
        override val search: String = "",
        override val canonical: ProviderCatalog? = null,
        override val searching: Boolean = false,
    ) : ProviderSelectionUiState
}

private fun canonicalCatalog(source: ProviderState): ProviderCatalog? = when (source) {
    is Readiness.Ready -> source.state.catalog
    is Readiness.Partial -> source.state.catalog
    Readiness.Loading, Readiness.NotSetUp -> null
}?.copy(refreshing = false, refreshError = null, modelEffort = null, connectedDraftId = null)

class ProviderSelectionViewModel(private val session: ProviderModelsClient) : ViewModel() {
    private var activeLoad: Job? = null
    private val stateful: Stateful<ProviderSelectionUiState> = stateful(
        scope = viewModelScope,
        initial = ProviderSelectionUiState.Loading(canonical = canonicalCatalog(session.state.value)),
        reduce = { source ->
            val canonical = canonicalCatalog(source)
            when (this) {
                is ProviderSelectionUiState.Loading -> copy(canonical = canonical)
                is ProviderSelectionUiState.Loaded -> copy(canonical = canonical)
                is ProviderSelectionUiState.Failed -> copy(canonical = canonical)
            }
        },
        combined = session.state,
    )
    val state: StateFlow<ProviderSelectionUiState> = stateful.state

    init {
        viewModelScope.launch {
            state.map { it.canonical }.distinctUntilChanged().collect { startLoad(state.value.search) }
        }
    }

    private fun startLoad(search: String) {
        activeLoad?.cancel()
        activeLoad = viewModelScope.launch { load(search) }
    }

    fun updateSearch(search: String) {
        if (state.value.search == search) return
        startLoad(search)
    }

    suspend fun load(search: String = "") {
        val stamp = UUID.randomUUID().toString()
        stateful.update {
            when (this) {
                is ProviderSelectionUiState.Loading -> copy(queryId = stamp, search = search, searching = true)
                is ProviderSelectionUiState.Loaded -> copy(queryId = stamp, search = search, searching = true)
                is ProviderSelectionUiState.Failed -> copy(queryId = stamp, search = search, searching = true)
            }
        }
        try {
            val result = captureResult({ it.message ?: "Could not load provider settings." }) {
                session.query(ProviderQuery(providerSearch = search))
            }.flatMap { it }
            currentCoroutineContext().ensureActive()
            stateful.update {
                if (queryId != stamp) return@update this
                when (result) {
                    is Result.Success -> ProviderSelectionUiState.Loaded(
                        matchingProviders(result.value),
                        queryId = queryId,
                        search = this.search,
                        canonical = canonical,
                        searching = false,
                    )
                    is Result.Failure -> when (this) {
                        is ProviderSelectionUiState.Loaded -> copy(error = result.error, searching = false)
                        is ProviderSelectionUiState.Loading, is ProviderSelectionUiState.Failed -> ProviderSelectionUiState.Failed(
                            result.error,
                            queryId,
                            this.search,
                            canonical,
                            searching = false,
                        )
                    }
                }
            }
        } finally {
            stateful.update {
                if (queryId != stamp) return@update this
                when (this) {
                    is ProviderSelectionUiState.Loading -> copy(searching = false)
                    is ProviderSelectionUiState.Loaded -> copy(searching = false)
                    is ProviderSelectionUiState.Failed -> copy(searching = false)
                }
            }
        }
    }
}

private fun matchingProviders(catalog: ProviderCatalog): List<ModelProvider> = catalog.providerMatches.distinct()
    .mapNotNull { id -> catalog.providers.firstOrNull { it.id == id } }
    .filter { it.methods.isNotEmpty() }
