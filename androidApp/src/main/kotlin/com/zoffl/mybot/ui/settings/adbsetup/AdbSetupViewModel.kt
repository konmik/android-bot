package com.zoffl.mybot.ui.settings.adbsetup

import android.Manifest
import com.zoffl.mybot.device.AdbSetupState
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.device.DeviceState
import com.zoffl.mybot.readiness.Readiness
import com.zoffl.mybot.ui.adb.AdbSetupStatusKind
import com.zoffl.mybot.ui.adb.PairingStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class AdbSetupUiState(
    val connection: AdbSetupConnection = AdbSetupConnection.Disconnected,
    val status: String = "",
    val kind: AdbSetupStatusKind = AdbSetupStatusKind.Info,
    val notice: String = "",
)

data class AdbSetupActions(
    val missingPermissions: () -> List<String>,
    val requestPermissions: (List<String>) -> Unit,
    val notificationsEnabled: () -> Boolean,
    val startPairing: () -> Unit,
)

class AdbSetupViewModel(
    private val savedState: SavedStateHandle,
    private val device: StateFlow<DeviceState>,
    private val setup: StateFlow<AdbSetupState>,
    private val pairing: StateFlow<PairingStatus>,
) : ViewModel() {
    private val mutableState = MutableStateFlow<AdbSetupUiState>(presentation(
        device.value, setup.value.enabled, pairing.value,
        savedState.get<String>("notice").orEmpty(),
    ))
    val state = mutableState.asStateFlow()
    private var actions: AdbSetupActions? = null

    init {
        viewModelScope.launch {
            combine(device, setup, pairing) { connection, active, status ->
                Triple(connection, active.enabled, status)
            }.collect { (connected, active, status) ->
                mutableState.update { presentation(connected, active, status, it.notice) }
            }
        }
    }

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
        mutableState.update {
            presentation(device.value, setup.value.enabled, pairing.value, value)
        }
    }

    private fun presentation(device: DeviceState, enabled: Boolean, pairing: PairingStatus, notice: String) = AdbSetupUiState(
        connection = when (device) {
            is Readiness.Ready -> AdbSetupConnection.Connected
            is Readiness.Partial, Readiness.Loading, Readiness.NotSetUp ->
                if (enabled) AdbSetupConnection.Waiting else AdbSetupConnection.Disconnected
        },
        status = notice.ifEmpty { if (pairing.showOnScreen) pairing.message else "" },
        kind = if (notice.isNotEmpty()) AdbSetupStatusKind.Error else pairing.kind,
        notice = notice,
    )
}

