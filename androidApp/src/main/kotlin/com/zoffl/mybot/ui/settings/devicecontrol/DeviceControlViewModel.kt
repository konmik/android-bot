package com.zoffl.mybot.ui.settings.devicecontrol

import androidx.lifecycle.ViewModel
import com.zoffl.mybot.stateful.device.DeviceState
import kotlinx.coroutines.flow.StateFlow

class DeviceControlViewModel(device: StateFlow<DeviceState>) : ViewModel() {
    val state = device
}
