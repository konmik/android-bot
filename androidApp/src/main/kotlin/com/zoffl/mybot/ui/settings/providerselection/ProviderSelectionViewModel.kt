package com.zoffl.mybot.ui.settings.providerselection

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderQuery
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.utils.restartableLoadOperation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

data class ProviderSelectionUiState(
    val search: String = "", val catalog: ProviderCatalog? = null,
    val loading: Boolean = false, val error: String? = null,
)

class ProviderSelectionViewModel(private val session: ProviderModelsClient) : ViewModel() {
    private val mutableState = MutableStateFlow(ProviderSelectionUiState(loading = true))
    val state = mutableState.asStateFlow()
    private val loadQuery = viewModelScope.restartableLoadOperation(
        load = { session.query(query()) },
        exceptionToFailure = { it.message ?: "Could not load provider settings." },
        onResult = { result ->
            val current = state.value
            mutableState.value = when (result) {
                is Result.Success -> current.copy(catalog = result.value, loading = false)
                is Result.Failure -> current.copy(error = result.error, loading = false)
            }
        },
    )

    init { loadQuery() }

    fun editSearch(value: String) {
        val current = state.value
        if (value == current.search) return
        mutableState.value = current.copy(search = value, loading = true, error = null)
        loadQuery()
    }

    fun query() = ProviderQuery(providerSearch = state.value.search)

    fun providers(catalog: ProviderCatalog) = catalog.providerMatches.distinct()
        .mapNotNull { id -> catalog.providers.firstOrNull { it.id == id } }
        .filter { it.methods.isNotEmpty() }
}
