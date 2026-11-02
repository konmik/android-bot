package com.zoffl.mybot.ui.settings.devicecontrol

import com.zoffl.mybot.stateful.device.DeviceControl
import androidx.lifecycle.ViewModel

class DeviceControlViewModel(device: DeviceControl) : ViewModel() {
    val state = device.state
}
