package com.zoffl.mybot.ui.settings.providerselection

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.ProviderQuery
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.utils.restartableLoadOperation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class ProviderSelectionMethod(val id: String, val label: String) {
    Account("oauth", "Sign in with an account"),
    ApiKey("api_key", "Sign in with an API key"),
}

data class ProviderSelectionUiState(
    val method: ProviderSelectionMethod, val search: String = "", val catalog: ProviderCatalog? = null,
    val loading: Boolean = false, val error: String? = null,
)

class ProviderSelectionViewModel(private val session: ProviderModelsClient, private val savedState: SavedStateHandle) : ViewModel() {
    private val mutableState = MutableStateFlow(ProviderSelectionUiState(
        method = savedState.get<ProviderSelectionMethod>("authentication-method") ?: ProviderSelectionMethod.Account,
        loading = true,
    ))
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

    fun selectMethod(method: ProviderSelectionMethod) {
        val current = state.value
        if (method == current.method) return
        savedState["authentication-method"] = method
        mutableState.value = current.copy(method = method, catalog = null, loading = true, error = null)
        loadQuery()
    }

    fun editSearch(value: String) {
        val current = state.value
        if (value == current.search) return
        mutableState.value = current.copy(search = value, loading = true, error = null)
        loadQuery()
    }

    fun query(): ProviderQuery {
        val current = state.value
        return ProviderQuery(providerSearch = current.search, method = current.method.id)
    }

    fun providers(catalog: ProviderCatalog, method: ProviderSelectionMethod) = catalog.providerMatches.distinct()
        .mapNotNull { id -> catalog.providers.firstOrNull { it.id == id } }
        .filter { provider -> provider.methods.any { it.id == method.id } }
}
