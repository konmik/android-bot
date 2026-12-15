package com.zoffl.mybot.ui.settings.devicecontrol

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.stateful.device.DeviceState
import com.zoffl.mybot.stateful.readiness.Readiness
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

sealed interface DeviceControlUiState {
    data object Connected : DeviceControlUiState
    data object Disconnected : DeviceControlUiState
}

private fun deviceControlUiState(device: DeviceState): DeviceControlUiState =
    if (device is Readiness.Ready && device.state.connected) DeviceControlUiState.Connected
    else DeviceControlUiState.Disconnected

class DeviceControlViewModel(device: AndroidDeviceControl) : ViewModel() {
    val state: StateFlow<DeviceControlUiState> = device.state
        .map(::deviceControlUiState)
        .stateIn(viewModelScope, SharingStarted.Eagerly, deviceControlUiState(device.state.value))
}
