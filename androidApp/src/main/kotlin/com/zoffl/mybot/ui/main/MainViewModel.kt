package com.zoffl.mybot.ui.main

import androidx.lifecycle.ViewModel
import com.zoffl.mybot.ui.AppStateService

internal class MainViewModel(service: AppStateService) : ViewModel() {
    val state = service.state

    fun openDeviceControl(open: () -> Unit) = open()
}
