package com.zoffl.mybot.ui.settings.adbsetup

import com.zoffl.mybot.stateful.device.DeviceControl
import com.zoffl.mybot.stateful.device.AdbSetup
import com.zoffl.mybot.stateful.device.AdbPairingState
import android.Manifest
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

interface AdbSetupActions {
    fun missingPermissions(): List<String>
    fun requestPermissions(permissions: List<String>)
    fun notificationsEnabled(): Boolean
    fun startPairing()
}

fun AdbSetupActions(
    missingPermissions: () -> List<String>,
    requestPermissions: (List<String>) -> Unit,
    notificationsEnabled: () -> Boolean,
    startPairing: () -> Unit,
): AdbSetupActions = object : AdbSetupActions {
    override fun missingPermissions() = missingPermissions.invoke()
    override fun requestPermissions(permissions: List<String>) = requestPermissions.invoke(permissions)
    override fun notificationsEnabled() = notificationsEnabled.invoke()
    override fun startPairing() = startPairing.invoke()
}

class AdbSetupViewModel(
    private val savedState: SavedStateHandle,
    private val device: DeviceControl,
    private val setup: AdbSetup,
    private val pairing: AdbPairingState,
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
        val missing = current.missingPermissions()
        if (missing.isNotEmpty()) current.requestPermissions(missing)
        else beginPairing(current)
    }

    fun permissionsReturned(granted: Boolean) {
        if (permissionsResult(granted)) actions?.let(::beginPairing)
    }

    private fun beginPairing(current: AdbSetupActions) {
        if (startPairing(current.notificationsEnabled())) current.startPairing()
    }

    fun requiredPermissions(notificationsGranted: Boolean, localNetworkGranted: Boolean) = buildList {
        if (!notificationsGranted) add(Manifest.permission.POST_NOTIFICATIONS)
        if (!localNetworkGranted) add("android.permission.ACCESS_LOCAL_NETWORK")
    }

    fun permissionsResult(granted: Boolean): Boolean {
        if (!granted) showNotice("Allow notifications and local network access to pair this phone.")
        return granted
    }

    fun startPairing(notificationsEnabled: Boolean): Boolean {
        if (!notificationsEnabled) {
            showNotice("Allow notifications to enter the pairing code while Settings is open.")
            return false
        }
        showNotice("")
        return true
    }

    private fun showNotice(value: String) {
        savedState["notice"] = value
    }

    private fun presentation(device: DeviceState, setup: AdbSetupState, pairing: PairingStatus, notice: String) = AdbSetupUiState(
        connection = when (device) {
            is Readiness.Ready -> AdbSetupConnection.Connected
            is Readiness.Partial, Readiness.Loading, Readiness.NotSetUp ->
                if (setup.enabled) AdbSetupConnection.Waiting else AdbSetupConnection.Disconnected
        },
        status = notice.ifEmpty { if (pairing.showOnScreen) pairing.message else "" },
        kind = if (notice.isNotEmpty()) AdbSetupStatusKind.Error else pairing.kind,
        notice = notice,
    )
}

