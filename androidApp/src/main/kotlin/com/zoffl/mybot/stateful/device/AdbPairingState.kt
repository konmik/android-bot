package com.zoffl.mybot.stateful.device

import com.zoffl.mybot.utils.component.StatefulComponentBase

enum class AdbSetupStatusKind { Info, Progress, Success, Error }

data class PairingStatus(val message: String, val showOnScreen: Boolean = true, val kind: AdbSetupStatusKind = AdbSetupStatusKind.Info)

class AdbPairingState : StatefulComponentBase<PairingStatus>({ PairingStatus("") })

fun createAdbPairingState(): AdbPairingState = AdbPairingState()
