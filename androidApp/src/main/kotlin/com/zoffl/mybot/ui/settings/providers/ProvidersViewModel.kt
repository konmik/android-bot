package com.zoffl.mybot.ui.settings.providers

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.settings.ProviderCatalog
import com.zoffl.mybot.ui.AppStateService
import com.zoffl.mybot.ui.ModelReadiness
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

data class ProvidersUiState(val catalog: ProviderCatalog? = null, val loading: Boolean = false, val error: String? = null)

class ProvidersViewModel(service: AppStateService) : ViewModel() {
    val state = service.state.map { app ->
        ProvidersUiState(app.providerCatalog, app.modelReadiness == ModelReadiness.Loading, app.providerFailure)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, ProvidersUiState(service.state.value.providerCatalog,
        service.state.value.modelReadiness == ModelReadiness.Loading, service.state.value.providerFailure))
}
