package com.zoffl.mybot.ui.settings.devicecontrol

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.stateful.device.DeviceState
import com.zoffl.mybot.stateful.device.VirtualScreenSettings
import com.zoffl.mybot.stateful.device.VirtualScreenSettingsState
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.stateful
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

data class DeviceControlUiState(
    val connected: Boolean = false,
    val virtualScreenAlwaysOn: Boolean = false,
    val savingVirtualScreenAlwaysOn: Boolean = false,
    val virtualScreenError: String? = null,
)

private fun deviceControlUiState(
    device: DeviceState,
    virtualScreen: VirtualScreenSettingsState,
): DeviceControlUiState = DeviceControlUiState(
    connected = device is Readiness.Ready && device.state.connected,
    virtualScreenAlwaysOn = virtualScreen.alwaysOn,
    savingVirtualScreenAlwaysOn = virtualScreen.saving,
    virtualScreenError = virtualScreen.error,
)

class DeviceControlViewModel(
    device: AndroidDeviceControl,
    private val virtualScreenSettings: VirtualScreenSettings,
) : ViewModel() {
    private val stateful: Stateful<DeviceControlUiState> = stateful(
        scope = viewModelScope,
        initial = deviceControlUiState(device.state.value, virtualScreenSettings.state.value),
        reduce = { (deviceState, virtualScreenState) -> deviceControlUiState(deviceState, virtualScreenState) },
        combined = combine(device.state, virtualScreenSettings.state, ::Pair),
    )
    val state: StateFlow<DeviceControlUiState> = stateful.state

    init {
        viewModelScope.launch { virtualScreenSettings.ensureLoaded() }
    }

    fun setVirtualScreenAlwaysOn(enabled: Boolean) {
        viewModelScope.launch { virtualScreenSettings.setAlwaysOn(enabled) }
    }
}
