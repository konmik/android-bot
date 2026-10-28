package com.zoffl.mybot.ui.settings.devicecontrol

import androidx.lifecycle.ViewModel
import com.zoffl.mybot.ui.AppStateService

internal class DeviceControlViewModel(service: AppStateService) : ViewModel() {
    val state = service.state
}
