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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

sealed interface ProviderSelectionUiState {
    val queryId: String?
    val search: String
    val source: ProviderState

    data class Loading(
        override val queryId: String? = null,
        override val search: String = "",
        override val source: ProviderState = Readiness.Loading,
    ) : ProviderSelectionUiState

    data class Loaded(
        val providers: List<ModelProvider>,
        val error: String? = null,
        override val queryId: String? = null,
        override val search: String = "",
        override val source: ProviderState = Readiness.Loading,
    ) : ProviderSelectionUiState

    data class Failed(
        val error: String,
        override val queryId: String? = null,
        override val search: String = "",
        override val source: ProviderState = Readiness.Loading,
    ) : ProviderSelectionUiState
}

class ProviderSelectionViewModel(private val session: ProviderModelsClient) : ViewModel() {
    private val stateful: Stateful<ProviderSelectionUiState> = stateful(
        scope = viewModelScope,
        initial = ProviderSelectionUiState.Loading(source = session.state.value),
        reduce = { source ->
            when (this) {
                is ProviderSelectionUiState.Loading -> copy(source = source)
                is ProviderSelectionUiState.Loaded -> copy(source = source)
                is ProviderSelectionUiState.Failed -> copy(source = source)
            }
        },
        combined = session.state,
    )
    val state: StateFlow<ProviderSelectionUiState> = stateful.state

    init {
        viewModelScope.launch {
            state.map { it.source }.distinctUntilChanged().collect { load(state.value.search) }
        }
    }

    suspend fun load(search: String = "") {
        val stamp = UUID.randomUUID().toString()
        stateful.update {
            when (this) {
                is ProviderSelectionUiState.Loading -> copy(queryId = stamp, search = search)
                is ProviderSelectionUiState.Loaded -> copy(queryId = stamp, search = search)
                is ProviderSelectionUiState.Failed -> copy(queryId = stamp, search = search)
            }
        }
        val result = captureResult({ it.message ?: "Could not load provider settings." }) {
            session.query(ProviderQuery(providerSearch = search))
        }.flatMap { it }
        currentCoroutineContext().ensureActive()
        stateful.update {
            if (queryId != stamp) return@update this
            when (result) {
                is Result.Success -> ProviderSelectionUiState.Loaded(matchingProviders(result.value), queryId = queryId, search = this.search, source = source)
                is Result.Failure -> when (this) {
                    is ProviderSelectionUiState.Loaded -> copy(error = result.error)
                    is ProviderSelectionUiState.Loading, is ProviderSelectionUiState.Failed -> ProviderSelectionUiState.Failed(result.error, queryId, this.search, source)
                }
            }
        }
    }
}

private fun matchingProviders(catalog: ProviderCatalog): List<ModelProvider> = catalog.providerMatches.distinct()
    .mapNotNull { id -> catalog.providers.firstOrNull { it.id == id } }
    .filter { it.methods.isNotEmpty() }
