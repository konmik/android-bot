package com.zoffl.mybot.ui.settings.providerselection

import androidx.lifecycle.ViewModel
import com.zoffl.mybot.gateway.settings.ModelProvider
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderQuery
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.flatMap
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class ProviderSelectionUiState(
    val providers: List<ModelProvider> = emptyList(),
    val loaded: Boolean = false,
    val loading: Boolean = true,
    val error: String? = null,
)

class ProviderSelectionViewModel(private val session: ProviderModelsClient) : ViewModel() {
    private val mutableState = MutableStateFlow(ProviderSelectionUiState())
    val state = mutableState.asStateFlow()

    suspend fun load(search: String = "") {
        mutableState.update { it.copy(loading = true, error = null) }
        val result = captureResult({ it.message ?: "Could not load provider settings." }) {
            session.query(ProviderQuery(providerSearch = search))
        }.flatMap { it }
        currentCoroutineContext().ensureActive()
        mutableState.update { current ->
            when (result) {
                is Result.Success -> current.copy(
                    providers = matchingProviders(result.value),
                    loaded = true,
                    loading = false,
                    error = null,
                )
                is Result.Failure -> current.copy(loading = false, error = result.error)
            }
        }
    }
}

private fun matchingProviders(catalog: ProviderCatalog): List<ModelProvider> = catalog.providerMatches.distinct()
    .mapNotNull { id -> catalog.providers.firstOrNull { it.id == id } }
    .filter { it.methods.isNotEmpty() }
