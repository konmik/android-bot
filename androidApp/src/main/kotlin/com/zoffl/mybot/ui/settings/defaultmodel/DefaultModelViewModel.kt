package com.zoffl.mybot.ui.settings.defaultmodel

import androidx.lifecycle.ViewModel
import com.zoffl.mybot.ui.AppStateService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class DefaultModelUiState(val search: String = "")

internal class DefaultModelViewModel(service: AppStateService) : ViewModel() {
    val appState = service.state
    private val mutableState = MutableStateFlow(DefaultModelUiState())
    val state = mutableState.asStateFlow()
    val search get() = state.value.search

    fun editSearch(value: String) { mutableState.value = DefaultModelUiState(value) }
    fun query(scope: String?, action: ModelQuery) { action(search, scope) }
    fun reset() { mutableState.value = DefaultModelUiState() }
}
