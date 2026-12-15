package com.zoffl.mybot.ui.settings.providerselection

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.gateway.settings.ModelProvider
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderQuery
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.flatMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

sealed interface ProviderSelectionUiState {
    data object Loading : ProviderSelectionUiState
    data class Loaded(val providers: List<ModelProvider>, val error: String? = null) : ProviderSelectionUiState
    data class Failed(val error: String) : ProviderSelectionUiState
}

class ProviderSelectionViewModel(private val session: ProviderModelsClient) : ViewModel() {
    private val mutableState = MutableStateFlow<ProviderSelectionUiState>(ProviderSelectionUiState.Loading)
    val state: StateFlow<ProviderSelectionUiState> = mutableState.asStateFlow()
    private val generation = AtomicLong(0L)
    @Volatile private var activeSearch: String = ""

    init {
        viewModelScope.launch {
            session.state.collect { load(activeSearch) }
        }
    }

    suspend fun load(search: String = "") {
        activeSearch = search
        val stamp = generation.incrementAndGet()
        val result = captureResult({ it.message ?: "Could not load provider settings." }) {
            session.query(ProviderQuery(providerSearch = search))
        }.flatMap { it }
        currentCoroutineContext().ensureActive()
        if (generation.get() != stamp) return
        mutableState.update { current ->
            when (result) {
                is Result.Success -> ProviderSelectionUiState.Loaded(matchingProviders(result.value))
                is Result.Failure -> when (current) {
                    is ProviderSelectionUiState.Loaded -> current.copy(error = result.error)
                    ProviderSelectionUiState.Loading, is ProviderSelectionUiState.Failed -> ProviderSelectionUiState.Failed(result.error)
                }
            }
        }
    }
}

private fun matchingProviders(catalog: ProviderCatalog): List<ModelProvider> = catalog.providerMatches.distinct()
    .mapNotNull { id -> catalog.providers.firstOrNull { it.id == id } }
    .filter { it.methods.isNotEmpty() }
