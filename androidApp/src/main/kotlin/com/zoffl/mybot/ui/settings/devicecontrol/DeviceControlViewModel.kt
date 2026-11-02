package com.zoffl.mybot.ui.settings.devicecontrol

import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import androidx.lifecycle.ViewModel

class DeviceControlViewModel(device: AndroidDeviceControl) : ViewModel() {
    val state = device.state
}
