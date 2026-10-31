package com.zoffl.mybot.ui.settings.searchcatalogue

import com.zoffl.mybot.result.Result
import com.zoffl.mybot.utils.restartableLoadOperation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.search.SearchState
import com.zoffl.mybot.readiness.Readiness
import com.zoffl.mybot.search.WebSearch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class SearchCatalogueUiState(val search: SearchState = Readiness.Loading, val query: String = "",
    val busy: Boolean = true, val message: String? = null)

class SearchCatalogueViewModel(private val settings: WebSearch) : ViewModel() {
    private val mutableState = MutableStateFlow(SearchCatalogueUiState(search = settings.state.value))
    val state = mutableState.asStateFlow()

    private val loadSettings = viewModelScope.restartableLoadOperation(
        load = settings::loadCatalogue,
        exceptionToFailure = { "Could not load search engines." },
        onResult = { result ->
            mutableState.update { current ->
                when (result) {
                    is Result.Success -> current.copy(search = settings.state.value, busy = false)
                    is Result.Failure -> current.copy(message = "Could not load search engines.", busy = false)
                }
            }
        },
    )

    init {
        viewModelScope.launch {
            settings.state.collect { source ->
                mutableState.update { it.copy(search = source) }
            }
        }
        when (val source = settings.state.value) {
            is Readiness.Ready -> if (!source.state.settings.catalogueLoaded) reload() else mutableState.update { it.copy(busy = false) }
            is Readiness.Partial -> if (source.state.settings?.catalogueLoaded != true) reload() else mutableState.update { it.copy(busy = false) }
            Readiness.Loading, Readiness.NotSetUp -> reload()
        }
    }

    fun editQuery(query: String) { mutableState.update { it.copy(query = query) } }

    fun reload() {
        mutableState.update { it.copy(busy = true, message = null) }
        loadSettings()
    }
}
