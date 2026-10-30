package com.zoffl.mybot.ui.adb

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

class AdbPairingState {
    private val mutableState = MutableStateFlow(PairingStatus(""))
    val state = mutableState.asStateFlow()

    fun update(status: PairingStatus) { mutableState.value = status }
}
