package com.zoffl.mybot.ui.main

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.ui.AppStateService
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn

internal class MainViewModel(service: AppStateService) : ViewModel() {
    val state = service.state.stateIn(viewModelScope, SharingStarted.Eagerly, service.state.value)

    fun openDeviceControl(open: () -> Unit) = open()
}
