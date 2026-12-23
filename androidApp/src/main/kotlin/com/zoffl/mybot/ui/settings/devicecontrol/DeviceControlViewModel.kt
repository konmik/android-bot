package com.zoffl.mybot.ui.settings.devicecontrol

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.stateful.device.DeviceState
import com.zoffl.mybot.stateful.device.VirtualScreenSettings
import com.zoffl.mybot.stateful.device.VirtualScreenSettingsState
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.stateful
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex

sealed interface VirtualScreenSectionState {
    data object Loading : VirtualScreenSectionState
    data class Loaded(
        val alwaysOn: Boolean,
        val saving: Boolean = false,
        val error: String? = null,
    ) : VirtualScreenSectionState
}

data class DeviceControlUiState(
    val connected: Boolean = false,
    val virtualScreen: VirtualScreenSectionState = VirtualScreenSectionState.Loading,
)

private fun retainedError(
    previous: DeviceControlUiState,
    virtualScreen: VirtualScreenSettingsState.Loaded,
): String? {
    val prior = previous.virtualScreen as? VirtualScreenSectionState.Loaded ?: return null
    return if (prior.alwaysOn == virtualScreen.alwaysOn) prior.error else null
}

private fun deviceControlUiState(
    device: DeviceState,
    virtualScreen: VirtualScreenSettingsState,
    error: String?,
): DeviceControlUiState = DeviceControlUiState(
    connected = device is Readiness.Ready && device.state.connected,
    virtualScreen = when (virtualScreen) {
        VirtualScreenSettingsState.Unloaded -> VirtualScreenSectionState.Loading
        is VirtualScreenSettingsState.Loaded -> VirtualScreenSectionState.Loaded(
            alwaysOn = virtualScreen.alwaysOn,
            saving = virtualScreen.saving,
            error = error,
        )
    },
)

private fun updateVirtualScreenError(
    state: DeviceControlUiState,
    error: String?,
): DeviceControlUiState {
    val section = state.virtualScreen as? VirtualScreenSectionState.Loaded ?: return state
    return state.copy(virtualScreen = section.copy(error = error))
}

class DeviceControlViewModel(
    device: AndroidDeviceControl,
    private val virtualScreenSettings: VirtualScreenSettings,
) : ViewModel() {
    private val saveGate = Mutex()
    private val stateful: Stateful<DeviceControlUiState> = stateful(
        scope = viewModelScope,
        initial = deviceControlUiState(device.state.value, virtualScreenSettings.state.value, error = null),
        reduce = { (deviceState, virtualScreenState) ->
            val error = when (virtualScreenState) {
                VirtualScreenSettingsState.Unloaded -> null
                is VirtualScreenSettingsState.Loaded -> retainedError(this, virtualScreenState)
            }
            deviceControlUiState(deviceState, virtualScreenState, error = error)
        },
        combined = combine(device.state, virtualScreenSettings.state, ::Pair),
    )
    val state: StateFlow<DeviceControlUiState> = stateful.state

    init {
        viewModelScope.launch { virtualScreenSettings.ensureLoaded() }
    }

    fun setVirtualScreenAlwaysOn(enabled: Boolean) {
        val current = virtualScreenSettings.state.value as? VirtualScreenSettingsState.Loaded ?: return
        if (current.saving || !saveGate.tryLock()) return
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                stateful.update { updateVirtualScreenError(this, error = null) }
                val result = virtualScreenSettings.setAlwaysOn(enabled)
                if (result is Result.Failure) {
                    stateful.update { updateVirtualScreenError(this, error = result.error) }
                }
            } finally {
                saveGate.unlock()
            }
        }
    }
}
