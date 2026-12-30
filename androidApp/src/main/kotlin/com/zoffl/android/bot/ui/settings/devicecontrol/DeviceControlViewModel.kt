package com.zoffl.android.bot.ui.settings.devicecontrol

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.android.bot.stateful.device.AndroidDeviceControl
import com.zoffl.android.bot.stateful.device.DeviceState
import com.zoffl.android.bot.stateful.device.VirtualScreenSettings
import com.zoffl.android.bot.stateful.device.VirtualScreenSettingsState
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.Stateful
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.log
import com.zoffl.android.bot.util.stateful
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

sealed interface VirtualScreenSectionState {
    data object Loading : VirtualScreenSectionState
    data class Loaded(val alwaysOn: Boolean) : VirtualScreenSectionState
}

data class DeviceControlUiState(
    val connected: Boolean = false,
    val virtualScreen: VirtualScreenSectionState = VirtualScreenSectionState.Loading,
)

private fun deviceControlUiState(
    device: DeviceState,
    virtualScreen: VirtualScreenSettingsState,
): DeviceControlUiState = DeviceControlUiState(
    connected = device is Readiness.Ready && device.state.connected,
    virtualScreen = when (virtualScreen) {
        VirtualScreenSettingsState.Unloaded -> VirtualScreenSectionState.Loading
        is VirtualScreenSettingsState.Loaded -> VirtualScreenSectionState.Loaded(
            alwaysOn = virtualScreen.alwaysOn,
        )
    },
)

class DeviceControlViewModel(
    device: AndroidDeviceControl,
    private val virtualScreenSettings: VirtualScreenSettings,
) : ViewModel() {
    private val stateful: Stateful<DeviceControlUiState> = stateful(
        scope = viewModelScope,
        initial = deviceControlUiState(device.state.value, virtualScreenSettings.state.value),
        reduce = { it },
        combined = combine(device.state, virtualScreenSettings.state, ::deviceControlUiState),
    )
    val state: StateFlow<DeviceControlUiState> = stateful.state

    init {
        viewModelScope.launch { virtualScreenSettings.ensureLoaded().handleFailure { log { it } } }
    }

    suspend fun setVirtualScreenAlwaysOn(enabled: Boolean): Result<Unit, String> =
        virtualScreenSettings.setAlwaysOn(enabled)
}
