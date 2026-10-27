package com.zoffl.mybot.ui.settings.devicecontrol

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.ui.AppStateService
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn

internal class DeviceControlViewModel(service: AppStateService) : ViewModel() {
    val state = service.state.stateIn(viewModelScope, SharingStarted.Eagerly, service.state.value)
}
