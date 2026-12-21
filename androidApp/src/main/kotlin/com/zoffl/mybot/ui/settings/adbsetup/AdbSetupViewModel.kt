package com.zoffl.mybot.ui.settings.adbsetup

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.gateway.device.AdbPairingLauncher
import com.zoffl.mybot.gateway.permissions.AppPermission
import com.zoffl.mybot.gateway.permissions.AppPermissionState
import com.zoffl.mybot.stateful.device.AdbAuthorizationTimeout
import com.zoffl.mybot.stateful.device.AdbAuthorizationTimeoutState
import com.zoffl.mybot.stateful.device.AdbPairing
import com.zoffl.mybot.stateful.device.AdbSetupState
import com.zoffl.mybot.stateful.device.AdbSetupStatusKind
import com.zoffl.mybot.stateful.device.AndroidAdbSetup
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.stateful.device.DeviceState
import com.zoffl.mybot.stateful.device.PairingStatus
import com.zoffl.mybot.stateful.device.kind
import com.zoffl.mybot.stateful.device.message
import com.zoffl.mybot.stateful.device.showOnScreen
import com.zoffl.mybot.stateful.permissions.AppPermissions
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.stateful
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine

enum class AdbPairingPermission(val message: String) {
    Notifications("Allow notifications to enter the pairing code while Settings is open."),
    LocalNetwork("Allow local network access in Android Settings to pair this phone."),
}

sealed interface AdbSetupUiState {
    data class Connected(
        val status: String,
        val kind: AdbSetupStatusKind,
        val timeoutDisabled: Boolean = true,
    ) : AdbSetupUiState

    data class TimeoutRequired(
        val status: String,
        val kind: AdbSetupStatusKind,
        val timeoutDisabled: Boolean = false,
    ) : AdbSetupUiState

    data class Waiting(
        val status: String,
        val kind: AdbSetupStatusKind,
        val timeoutDisabled: Boolean,
        val missingPermission: AdbPairingPermission?,
    ) : AdbSetupUiState

    data class Disconnected(
        val status: String,
        val kind: AdbSetupStatusKind,
        val timeoutDisabled: Boolean,
        val missingPermission: AdbPairingPermission?,
    ) : AdbSetupUiState
}

val AdbSetupUiState.status: String
    get() = when (this) {
        is AdbSetupUiState.Connected -> status
        is AdbSetupUiState.TimeoutRequired -> status
        is AdbSetupUiState.Waiting -> status
        is AdbSetupUiState.Disconnected -> status
    }

val AdbSetupUiState.kind: AdbSetupStatusKind
    get() = when (this) {
        is AdbSetupUiState.Connected -> kind
        is AdbSetupUiState.TimeoutRequired -> kind
        is AdbSetupUiState.Waiting -> kind
        is AdbSetupUiState.Disconnected -> kind
    }

val AdbSetupUiState.timeoutDisabled: Boolean
    get() = when (this) {
        is AdbSetupUiState.Connected -> timeoutDisabled
        is AdbSetupUiState.TimeoutRequired -> timeoutDisabled
        is AdbSetupUiState.Waiting -> timeoutDisabled
        is AdbSetupUiState.Disconnected -> timeoutDisabled
    }

private fun missingPairingPermission(missing: List<AppPermission>): AdbPairingPermission? = when {
    AppPermission.Notifications in missing -> AdbPairingPermission.Notifications
    AppPermission.LocalNetwork in missing -> AdbPairingPermission.LocalNetwork
    else -> null
}

private fun isDeviceConnected(device: DeviceState): Boolean =
    device is Readiness.Ready && device.state.connected

private fun connectedAdbState(
    status: String,
    kind: AdbSetupStatusKind,
    timeoutDisabled: Boolean,
): AdbSetupUiState = if (timeoutDisabled) {
    AdbSetupUiState.Connected(status, kind)
} else {
    AdbSetupUiState.TimeoutRequired(status, kind)
}

private fun disconnectedAdbState(
    device: DeviceState,
    setup: AdbSetupState,
    status: String,
    kind: AdbSetupStatusKind,
    timeoutDisabled: Boolean,
    blocker: AdbPairingPermission?,
): AdbSetupUiState = if (device is Readiness.Ready || setup.enabled) {
    AdbSetupUiState.Waiting(status, kind, timeoutDisabled, blocker)
} else {
    AdbSetupUiState.Disconnected(status, kind, timeoutDisabled, blocker)
}

private fun adbSetupPresentation(
    device: DeviceState,
    setup: AdbSetupState,
    pairing: PairingStatus,
    timeout: AdbAuthorizationTimeoutState,
    permissions: AppPermissionState,
): AdbSetupUiState {
    val status = if (pairing.showOnScreen) pairing.message else ""
    val blocker = missingPairingPermission(permissions.missing)
    return if (isDeviceConnected(device)) {
        connectedAdbState(status, pairing.kind, timeout.disabled)
    } else {
        disconnectedAdbState(device, setup, status, pairing.kind, timeout.disabled, blocker)
    }
}

class AdbSetupViewModel(
    device: AndroidDeviceControl,
    setup: AndroidAdbSetup,
    pairing: AdbPairing,
    timeout: AdbAuthorizationTimeout,
    private val permissions: AppPermissions,
    private val pairingLauncher: AdbPairingLauncher,
) : ViewModel() {
    private val stateful: Stateful<AdbSetupUiState> = stateful(
        scope = viewModelScope,
        initial = adbSetupPresentation(device.state.value, setup.state.value, pairing.state.value, timeout.state.value, permissions.state.value),
        reduce = { it },
        combined = combine(device.state, setup.state, pairing.state, timeout.state, permissions.state, ::adbSetupPresentation),
    )
    val state: StateFlow<AdbSetupUiState> = stateful.state

    init {
        timeout.startObserving()
    }

    suspend fun requestPairing(): Result<Unit, AdbPairingPermission> {
        permissions.refresh()
        val blocker = missingPairingPermission(permissions.state.value.missing)
        if (blocker != null) return Result.Failure(blocker)
        pairingLauncher.start()
        return Result.Success(Unit)
    }
}
