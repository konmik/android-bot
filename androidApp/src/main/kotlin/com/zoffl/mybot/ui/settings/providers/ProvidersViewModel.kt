package com.zoffl.mybot.ui.settings.providers

import androidx.lifecycle.ViewModel
import com.zoffl.mybot.ui.AppStateService

internal class ProvidersViewModel(service: AppStateService) : ViewModel() {
    val state = service.state
}
