package com.zoffl.mybot.ui.settings.providerselection

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import com.zoffl.mybot.settings.ProviderCatalog
import com.zoffl.mybot.settings.ProviderQuery

internal class ProviderSelectionViewModel(private val method: String) : ViewModel() {
    var search by mutableStateOf("")
        private set

    fun editSearch(value: String) { search = value }
    fun query() = ProviderQuery(providerSearch = search, method = method)
    fun providers(catalog: ProviderCatalog) = catalog.providerMatches.distinct()
        .mapNotNull { id -> catalog.providers.firstOrNull { it.id == id } }
        .filter { provider -> provider.methods.any { it.id == method } }
    fun reset() { search = "" }
}
