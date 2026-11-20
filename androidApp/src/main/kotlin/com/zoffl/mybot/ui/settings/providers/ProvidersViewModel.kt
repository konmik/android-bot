package com.zoffl.mybot.ui.settings.providers

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.util.handleFailure
import kotlinx.coroutines.launch
import com.zoffl.mybot.stateful.settings.ProviderModelsClient

class ProvidersViewModel(session: ProviderModelsClient) : ViewModel() {
    val state = session.state

    init {
        viewModelScope.launch { session.load().handleFailure { } }
    }
}
