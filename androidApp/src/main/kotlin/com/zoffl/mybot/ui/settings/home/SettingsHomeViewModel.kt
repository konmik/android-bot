package com.zoffl.mybot.ui.settings.home

import androidx.lifecycle.ViewModel
import com.zoffl.mybot.ui.AppStateService

internal class SettingsHomeViewModel(service: AppStateService) : ViewModel() {
    val state = service.state
}
