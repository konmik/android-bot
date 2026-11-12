package com.zoffl.mybot.stateful.device

import com.zoffl.mybot.utils.component.StatefulState

enum class AdbSetupStatusKind { Info, Progress, Success, Error }

data class PairingStatus(val message: String, val showOnScreen: Boolean = true, val kind: AdbSetupStatusKind = AdbSetupStatusKind.Info)

class AdbPairingState {
    private val stateful = StatefulState(PairingStatus(""))
    val state = stateful.state
    val update = stateful.update
}
