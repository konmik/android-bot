package com.zoffl.mybot.ui.settings.defaultmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.ui.AppStateService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn

internal data class DefaultModelUiState(val search: String = "")

internal class DefaultModelViewModel(service: AppStateService, private val onQuery: ModelQuery) : ViewModel() {
    val appState = service.state.stateIn(viewModelScope, SharingStarted.Eagerly, service.state.value)
    private val mutableState = MutableStateFlow(DefaultModelUiState())
    val state = mutableState.asStateFlow()
    val search get() = state.value.search
    private var started = false

    fun start() {
        if (started) return
        started = true
        query(appState.value.settingsCatalog?.scope)
    }

    fun editSearch(value: String) {
        if (value == search) return
        mutableState.value = state.value.copy(search = value)
        query(appState.value.settingsCatalog?.scope)
    }

    fun query(scope: String?) = onQuery(search, scope)
}
