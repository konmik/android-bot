package com.zoffl.mybot.ui.settings.devicecontrol

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.stateful.device.DeviceState
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.stateful
import kotlinx.coroutines.flow.StateFlow

sealed interface DeviceControlUiState {
    data object Connected : DeviceControlUiState
    data object Disconnected : DeviceControlUiState
}

private fun deviceControlUiState(device: DeviceState): DeviceControlUiState =
    if (device is Readiness.Ready && device.state.connected) DeviceControlUiState.Connected
    else DeviceControlUiState.Disconnected

class DeviceControlViewModel(device: AndroidDeviceControl) : ViewModel() {
    private val stateful: Stateful<DeviceControlUiState> = stateful(
        scope = viewModelScope,
        initial = deviceControlUiState(device.state.value),
        reduce = { deviceControlUiState(it) },
        combined = device.state,
    )
    val state: StateFlow<DeviceControlUiState> = stateful.state
}
