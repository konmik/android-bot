package com.zoffl.mybot.ui.settings.devicecontrol

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.device.DeviceControlState
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn

class DeviceControlViewModel(device: StateFlow<DeviceControlState>) : ViewModel() {
    val state = device.stateIn(viewModelScope, SharingStarted.Eagerly, device.value)
}
