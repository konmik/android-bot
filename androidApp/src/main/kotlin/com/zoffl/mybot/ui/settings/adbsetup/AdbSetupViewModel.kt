package com.zoffl.mybot.ui.settings.adbsetup

import com.zoffl.mybot.stateful.device.AdbAuthorizationTimeout
import com.zoffl.mybot.stateful.device.AdbAuthorizationTimeoutState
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
import kotlinx.coroutines.launch

enum class AdbPairingPermission(val message: String) {
    Notifications("Allow notifications to enter the pairing code while Settings is open."),
    LocalNetwork("Allow local network access in Android Settings to pair this phone."),
}

data class AdbSetupUiState(
    val connection: AdbSetupConnection = AdbSetupConnection.Disconnected,
    val status: String = "",
    val kind: AdbSetupStatusKind = AdbSetupStatusKind.Info,
    val missingPermission: AdbPairingPermission? = null,
    val timeoutDisabled: Boolean = false,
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
    private val timeout: AdbAuthorizationTimeout,
) : ViewModel() {
    private val missingPermission = savedState.getStateFlow<AdbPairingPermission?>("missing-pairing-permission", null)
    val state: StateFlow<AdbSetupUiState> = combine(device.state, setup.state, pairing.state, timeout.state, missingPermission, ::presentation)
        .stateIn(
            viewModelScope,
            SharingStarted.Eagerly,
            presentation(device.state.value, setup.state.value, pairing.state.value, timeout.state.value, missingPermission.value),
        )
    private var actions: AdbSetupActions? = null

    init {
        viewModelScope.launch { timeout.observe() }
    }

    fun bind(actions: AdbSetupActions) {
        this.actions = actions
    }

    fun requestPairing() {
        val current = actions ?: return
        val blocker = when {
            !current.notificationsEnabled() -> AdbPairingPermission.Notifications
            !current.localNetworkGranted() -> AdbPairingPermission.LocalNetwork
            else -> null
        }
        savedState["missing-pairing-permission"] = blocker
        if (blocker == null) current.startPairing()
    }

    private fun presentation(
        device: DeviceState,
        setup: AdbSetupState,
        pairing: PairingStatus,
        timeout: AdbAuthorizationTimeoutState,
        missingPermission: AdbPairingPermission?,
    ): AdbSetupUiState {
        val connected = device is Readiness.Ready && device.state.connected
        val connection = when {
            connected && timeout.disabled -> AdbSetupConnection.Connected
            connected -> AdbSetupConnection.TimeoutRequired
            device is Readiness.Ready || setup.enabled -> AdbSetupConnection.Waiting
            else -> AdbSetupConnection.Disconnected
        }
        val effectivePermission = missingPermission.takeIf {
            connection == AdbSetupConnection.Disconnected || connection == AdbSetupConnection.Waiting
        }
        return AdbSetupUiState(
            connection = connection,
            status = effectivePermission?.message ?: if (pairing.showOnScreen) pairing.message else "",
            kind = if (effectivePermission != null) AdbSetupStatusKind.Error else pairing.kind,
            missingPermission = effectivePermission,
            timeoutDisabled = timeout.disabled,
        )
    }
}
