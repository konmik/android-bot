package com.zoffl.mybot.ui.settings.adbsetup

import android.Manifest
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.ui.AppStateService
import com.zoffl.mybot.ui.adb.AdbSetupStatusKind
import com.zoffl.mybot.ui.adb.PairingStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal data class AdbSetupUiState(
    val connection: AdbSetupConnection = AdbSetupConnection.Disconnected,
    val status: String = "",
    val kind: AdbSetupStatusKind = AdbSetupStatusKind.Info,
    val notice: String = "",
)

internal data class AdbSetupActions(
    val missingPermissions: () -> List<String>,
    val requestPermissions: (List<String>) -> Unit,
    val notificationsEnabled: () -> Boolean,
    val startPairing: () -> Unit,
)

internal class AdbSetupViewModel(
    private val savedState: SavedStateHandle,
    private val service: AppStateService,
    private val enabled: StateFlow<Boolean>,
    private val pairing: StateFlow<PairingStatus>,
) : ViewModel() {
    private val mutableState = MutableStateFlow(presentation(
        service.state.value.deviceControlConnected, enabled.value, pairing.value,
        savedState.get<String>("notice").orEmpty(),
    ))
    val state = mutableState.asStateFlow()
    private var actions: AdbSetupActions? = null

    init {
        viewModelScope.launch {
            combine(service.state, enabled, pairing) { app, active, status ->
                Triple(app.deviceControlConnected, active, status)
            }.collect { (connected, active, status) ->
                mutableState.update { presentation(connected, active, status, it.notice) }
            }
        }
    }

    fun bind(actions: AdbSetupActions) {
        this.actions = actions
    }

    fun requestPairing() {
        val current = checkNotNull(actions)
        val missing = current.missingPermissions()
        if (missing.isNotEmpty()) current.requestPermissions(missing)
        else beginPairing(current)
    }

    fun permissionsReturned(granted: Boolean) {
        if (permissionsResult(granted)) beginPairing(checkNotNull(actions))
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
            presentation(service.state.value.deviceControlConnected, enabled.value, pairing.value, value)
        }
    }

    private fun presentation(connected: Boolean, enabled: Boolean, pairing: PairingStatus, notice: String) = AdbSetupUiState(
        connection = when {
            connected -> AdbSetupConnection.Connected
            enabled -> AdbSetupConnection.Waiting
            else -> AdbSetupConnection.Disconnected
        },
        status = notice.ifEmpty { if (pairing.showOnScreen) pairing.message else "" },
        kind = if (notice.isNotEmpty()) AdbSetupStatusKind.Error else pairing.kind,
        notice = notice,
    )
}

