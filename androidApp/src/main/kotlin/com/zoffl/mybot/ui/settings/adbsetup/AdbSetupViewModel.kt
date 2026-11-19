package com.zoffl.mybot.ui.settings.adbsetup

import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.stateful.device.AndroidAdbSetup
import com.zoffl.mybot.stateful.device.AdbPairing
import com.zoffl.mybot.stateful.device.AdbSetupState
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.stateful.device.DeviceState
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.device.AdbSetupStatusKind
import com.zoffl.mybot.stateful.device.PairingStatus
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.combine

data class AdbSetupUiState(
    val connection: AdbSetupConnection = AdbSetupConnection.Disconnected,
    val status: String = "",
    val kind: AdbSetupStatusKind = AdbSetupStatusKind.Info,
    val notice: String = "",
)

class AdbSetupActions(
    private val notificationsEnabled: () -> Boolean,
    private val localNetworkGranted: () -> Boolean,
    private val startPairing: () -> Unit,
) {
    fun notificationsEnabled() = notificationsEnabled.invoke()
    fun localNetworkGranted() = localNetworkGranted.invoke()
    fun startPairing() = startPairing.invoke()
}

class AdbSetupViewModel(
    private val savedState: SavedStateHandle,
    private val device: AndroidDeviceControl,
    private val setup: AndroidAdbSetup,
    private val pairing: AdbPairing,
) : ViewModel() {
    private val notice = savedState.getStateFlow("notice", "")
    val state: StateFlow<AdbSetupUiState> = combine(device.state, setup.state, pairing.state, notice, ::presentation)
        .stateIn(viewModelScope, SharingStarted.Eagerly,
            presentation(device.state.value, setup.state.value, pairing.state.value, notice.value))
    private var actions: AdbSetupActions? = null

    fun bind(actions: AdbSetupActions) {
        this.actions = actions
    }

    fun requestPairing() {
        val current = actions ?: return
        if (!current.notificationsEnabled()) {
            showNotice("Allow notifications to enter the pairing code while Settings is open.")
            return
        }
        if (!current.localNetworkGranted()) {
            showNotice("Allow local network access in Android Settings to pair this phone.")
            return
        }
        showNotice("")
        current.startPairing()
    }

    private fun showNotice(value: String) {
        savedState["notice"] = value
    }

    private fun presentation(device: DeviceState, setup: AdbSetupState, pairing: PairingStatus, notice: String) = AdbSetupUiState(
        connection = when (device) {
            is Readiness.Ready -> if (device.state.connected) AdbSetupConnection.Connected else AdbSetupConnection.Waiting
            is Readiness.Partial, Readiness.Loading, Readiness.NotSetUp ->
                if (setup.enabled) AdbSetupConnection.Waiting else AdbSetupConnection.Disconnected
        },
        status = notice.ifEmpty { if (pairing.showOnScreen) pairing.message else "" },
        kind = if (notice.isNotEmpty()) AdbSetupStatusKind.Error else pairing.kind,
        notice = notice,
    )
}
