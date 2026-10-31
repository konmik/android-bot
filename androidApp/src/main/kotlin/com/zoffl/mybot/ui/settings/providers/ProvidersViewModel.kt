package com.zoffl.mybot.ui.settings.providers

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.settings.ProviderCatalog
import com.zoffl.mybot.settings.ProviderSession
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

data class ProvidersUiState(val catalog: ProviderCatalog? = null, val loading: Boolean = false, val error: String? = null)

class ProvidersViewModel(session: ProviderSession) : ViewModel() {
    val state = session.state.map { app ->
        ProvidersUiState(app.catalog, app.loading, app.error)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, ProvidersUiState(session.state.value.catalog,
        session.state.value.loading, session.state.value.error))
}
