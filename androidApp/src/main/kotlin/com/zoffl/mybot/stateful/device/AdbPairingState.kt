package com.zoffl.mybot.stateful.device

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class AdbSetupStatusKind { Info, Progress, Success, Error }

data class PairingStatus(val message: String, val showOnScreen: Boolean = true, val kind: AdbSetupStatusKind = AdbSetupStatusKind.Info)

class AdbPairingState {
    private val mutableState = MutableStateFlow(PairingStatus(""))
    val state = mutableState.asStateFlow()

    fun update(status: PairingStatus) { mutableState.value = status }
}
