package com.zoffl.mybot.ui.settings.providerselection

import androidx.lifecycle.ViewModel
import com.zoffl.mybot.ui.AppStateService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import com.zoffl.mybot.settings.ProviderCatalog
import com.zoffl.mybot.settings.ProviderQuery

internal data class ProviderSelectionUiState(val method: String, val search: String = "")

internal class ProviderSelectionViewModel(service: AppStateService, private val method: String) : ViewModel() {
    val appState = service.state
    private val mutableState = MutableStateFlow(ProviderSelectionUiState(method))
    val state = mutableState.asStateFlow()
    val search get() = state.value.search

    fun editSearch(value: String) { mutableState.value = state.value.copy(search = value) }
    fun query() = ProviderQuery(providerSearch = search, method = method)
    fun providers(catalog: ProviderCatalog) = catalog.providerMatches.distinct()
        .mapNotNull { id -> catalog.providers.firstOrNull { it.id == id } }
        .filter { provider -> provider.methods.any { it.id == method } }
    fun reset() { mutableState.value = state.value.copy(search = "") }
}
