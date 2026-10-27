package com.zoffl.mybot.ui.settings.providerselection

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.ui.AppStateService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import com.zoffl.mybot.settings.ProviderCatalog
import com.zoffl.mybot.settings.ProviderQuery

internal data class ProviderSelectionUiState(val method: String, val search: String = "")

internal class ProviderSelectionViewModel(service: AppStateService, private val method: String, private val onQuery: (ProviderQuery) -> Unit) : ViewModel() {
    val appState = service.state.stateIn(viewModelScope, SharingStarted.Eagerly, service.state.value)
    private val mutableState = MutableStateFlow(ProviderSelectionUiState(method))
    val state = mutableState.asStateFlow()
    val search get() = state.value.search

    private var started = false

    fun start() {
        if (started) return
        started = true
        onQuery(query())
    }

    fun editSearch(value: String) {
        if (value == search) return
        mutableState.value = state.value.copy(search = value)
        onQuery(query())
    }
    fun query() = ProviderQuery(providerSearch = search, method = method)
    fun providers(catalog: ProviderCatalog) = catalog.providerMatches.distinct()
        .mapNotNull { id -> catalog.providers.firstOrNull { it.id == id } }
        .filter { provider -> provider.methods.any { it.id == method } }
}
