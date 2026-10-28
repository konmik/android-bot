package com.zoffl.mybot.ui.adb

import android.Manifest
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import com.zoffl.mybot.ui.settings.adbsetup.AdbSetupConnection
import com.zoffl.mybot.ui.settings.adbsetup.AdbSetupStatusKind

internal data class AdbSetupUiState(val connection: AdbSetupConnection, val status: String, val kind: AdbSetupStatusKind)

internal class AdbSetupViewModel(private val savedState: SavedStateHandle) : ViewModel() {
    private var notice by mutableStateOf(savedState.get<String>("notice").orEmpty())

    fun presentation(connected: Boolean, enabled: Boolean, pairing: PairingStatus) = AdbSetupUiState(
        connection = when {
            connected -> AdbSetupConnection.Connected
            enabled -> AdbSetupConnection.Waiting
            else -> AdbSetupConnection.Disconnected
        },
        status = notice.ifEmpty { if (pairing.showOnScreen) pairing.message else "" },
        kind = if (notice.isNotEmpty()) AdbSetupStatusKind.Error else pairing.kind,
    )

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
        notice = value
        savedState["notice"] = value
    }
}
