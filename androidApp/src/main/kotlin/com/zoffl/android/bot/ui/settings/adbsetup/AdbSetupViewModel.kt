package com.zoffl.android.bot.ui.settings.adbsetup

import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.android.bot.R
import com.zoffl.android.bot.gateway.device.AdbPairingLauncher
import com.zoffl.android.bot.gateway.permissions.AppPermission
import com.zoffl.android.bot.gateway.permissions.AppPermissionState
import com.zoffl.android.bot.stateful.device.AdbAuthorizationTimeout
import com.zoffl.android.bot.stateful.device.AdbAuthorizationTimeoutState
import com.zoffl.android.bot.stateful.device.AdbPairing
import com.zoffl.android.bot.stateful.device.AdbSetupState
import com.zoffl.android.bot.stateful.device.AdbSetupStatusKind
import com.zoffl.android.bot.stateful.device.AndroidAdbSetup
import com.zoffl.android.bot.stateful.device.AndroidDeviceControl
import com.zoffl.android.bot.stateful.device.DeviceState
import com.zoffl.android.bot.stateful.device.PairingStatus
import com.zoffl.android.bot.stateful.device.kind
import com.zoffl.android.bot.stateful.device.messageRes
import com.zoffl.android.bot.stateful.device.showOnScreen
import com.zoffl.android.bot.stateful.permissions.AppPermissions
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.Stateful
import com.zoffl.android.bot.util.stateful
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

enum class AdbPairingPermission(@StringRes val messageRes: Int) {
    Notifications(R.string.adb_setup_permission_notifications),
    LocalNetwork(R.string.adb_setup_permission_local_network),
}

enum class AdbSetupNoticeKind { Info, Success, Error }

sealed interface AdbPairingFeedback {
    data object None : AdbPairingFeedback
    data object InProgress : AdbPairingFeedback
    data class Notice(
        @StringRes val messageRes: Int,
        val kind: AdbSetupNoticeKind,
    ) : AdbPairingFeedback
}

sealed interface AdbSetupConnection {
    data object Connected : AdbSetupConnection
    data object DisableTimeoutRequired : AdbSetupConnection
    data class NotConnected(
        val waiting: Boolean,
        val timeoutDisabled: Boolean,
        val missingPermission: AdbPairingPermission? = null,
    ) : AdbSetupConnection
}

data class AdbSetupUiState(
    val connection: AdbSetupConnection,
    val pairingFeedback: AdbPairingFeedback = AdbPairingFeedback.None,
)

private data class AdbSetupSources(
    val device: DeviceState,
    val setup: AdbSetupState,
    val pairing: PairingStatus,
    val timeout: AdbAuthorizationTimeoutState,
    val permissions: AppPermissionState,
)

private fun missingPairingPermission(missing: List<AppPermission>): AdbPairingPermission? = when {
    AppPermission.Notifications in missing -> AdbPairingPermission.Notifications
    AppPermission.LocalNetwork in missing -> AdbPairingPermission.LocalNetwork
    else -> null
}

private fun isDeviceConnected(device: DeviceState): Boolean =
    device is Readiness.Ready && device.state.connected

private fun noticeKindOf(kind: AdbSetupStatusKind): AdbSetupNoticeKind? = when (kind) {
    AdbSetupStatusKind.Info -> AdbSetupNoticeKind.Info
    AdbSetupStatusKind.Success -> AdbSetupNoticeKind.Success
    AdbSetupStatusKind.Error -> AdbSetupNoticeKind.Error
    AdbSetupStatusKind.Progress -> null
}

private fun pairingFeedbackOf(pairing: PairingStatus): AdbPairingFeedback {
    if (pairing.kind == AdbSetupStatusKind.Progress) return AdbPairingFeedback.InProgress
    if (!pairing.showOnScreen) return AdbPairingFeedback.None
    val messageRes = pairing.messageRes ?: return AdbPairingFeedback.None
    val kind = noticeKindOf(pairing.kind) ?: return AdbPairingFeedback.None
    return AdbPairingFeedback.Notice(messageRes, kind)
}

private fun connectionOf(sources: AdbSetupSources): AdbSetupConnection {
    if (isDeviceConnected(sources.device)) {
        return if (sources.timeout.disabled) AdbSetupConnection.Connected else AdbSetupConnection.DisableTimeoutRequired
    }
    return AdbSetupConnection.NotConnected(
        waiting = sources.device is Readiness.Ready || sources.setup.enabled,
        timeoutDisabled = sources.timeout.disabled,
        missingPermission = missingPairingPermission(sources.permissions.missing),
    )
}

private fun projectAdbSetupState(sources: AdbSetupSources): AdbSetupUiState = AdbSetupUiState(
    connection = connectionOf(sources),
    pairingFeedback = pairingFeedbackOf(sources.pairing),
)

class AdbSetupViewModel(
    private val device: AndroidDeviceControl,
    setup: AndroidAdbSetup,
    pairing: AdbPairing,
    timeout: AdbAuthorizationTimeout,
    private val permissions: AppPermissions,
    private val pairingLauncher: AdbPairingLauncher,
) : ViewModel() {
    private val stateful: Stateful<AdbSetupUiState> = stateful(
        scope = viewModelScope,
        initial = projectAdbSetupState(
            AdbSetupSources(
                device = device.state.value,
                setup = setup.state.value,
                pairing = pairing.state.value,
                timeout = timeout.state.value,
                permissions = permissions.state.value,
            ),
        ),
        reduce = { sources -> projectAdbSetupState(sources) },
        combined = combine(device.state, setup.state, pairing.state, timeout.state, permissions.state, ::AdbSetupSources),
    )
    val state: StateFlow<AdbSetupUiState> = stateful.state

    init {
        timeout.startObserving()
    }

    fun openDeveloperOptions(): Result<Unit, String> = pairingLauncher.openDeveloperOptions()

    suspend fun refreshPermissions() {
        permissions.refresh()
    }

    suspend fun requestPairing(): AdbPairingPermission? {
        if (isDeviceConnected(device.state.value)) return null
        coroutineScope {
            val currentJob = currentCoroutineContext()[Job]
            val cancelOnConnect = launch(start = CoroutineStart.UNDISPATCHED) {
                device.state.first(::isDeviceConnected)
                currentJob?.cancel()
            }
            try {
                permissions.refresh()
            } finally {
                cancelOnConnect.cancel()
            }
        }
        currentCoroutineContext().ensureActive()
        if (isDeviceConnected(device.state.value)) return null
        val blocker = missingPairingPermission(permissions.state.value.missing)
        if (blocker == null) pairingLauncher.start()
        return blocker
    }
}
