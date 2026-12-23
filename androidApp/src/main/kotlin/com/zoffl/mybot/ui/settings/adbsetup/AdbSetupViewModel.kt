package com.zoffl.mybot.ui.settings.adbsetup

import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.R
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
import com.zoffl.mybot.stateful.device.messageRes
import com.zoffl.mybot.stateful.device.showOnScreen
import com.zoffl.mybot.stateful.permissions.AppPermissions
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.stateful
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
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

sealed interface AdbPairingRequest {
    data object Idle : AdbPairingRequest
    data object Requesting : AdbPairingRequest
    data class Blocked(val permission: AdbPairingPermission) : AdbPairingRequest
}

sealed interface AdbSetupConnection {
    data object Connected : AdbSetupConnection
    data object TimeoutRequired : AdbSetupConnection
    data class NotConnected(
        val waiting: Boolean,
        val timeoutDisabled: Boolean,
        val pairingRequest: AdbPairingRequest = AdbPairingRequest.Idle,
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

private fun nextPairingRequest(
    current: AdbPairingRequest,
    missingPermissions: List<AppPermission>,
): AdbPairingRequest = when (current) {
    AdbPairingRequest.Idle -> AdbPairingRequest.Idle
    AdbPairingRequest.Requesting -> AdbPairingRequest.Requesting
    is AdbPairingRequest.Blocked -> if (current.permission == missingPairingPermission(missingPermissions)) {
        current
    } else {
        AdbPairingRequest.Idle
    }
}

private fun connectionOf(
    sources: AdbSetupSources,
    currentRequest: AdbPairingRequest,
): AdbSetupConnection {
    if (isDeviceConnected(sources.device)) {
        return if (sources.timeout.disabled) AdbSetupConnection.Connected else AdbSetupConnection.TimeoutRequired
    }
    return AdbSetupConnection.NotConnected(
        waiting = sources.device is Readiness.Ready || sources.setup.enabled,
        timeoutDisabled = sources.timeout.disabled,
        pairingRequest = nextPairingRequest(currentRequest, sources.permissions.missing),
    )
}

private fun projectAdbSetupState(
    sources: AdbSetupSources,
    currentRequest: AdbPairingRequest,
): AdbSetupUiState = AdbSetupUiState(
    connection = connectionOf(sources, currentRequest),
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
    private var activeRequestId: Long = 0L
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
            AdbPairingRequest.Idle,
        ),
        reduce = { sources ->
            val currentRequest = (connection as? AdbSetupConnection.NotConnected)?.pairingRequest ?: AdbPairingRequest.Idle
            projectAdbSetupState(sources, currentRequest)
        },
        combined = combine(device.state, setup.state, pairing.state, timeout.state, permissions.state, ::AdbSetupSources),
    )
    val state: StateFlow<AdbSetupUiState> = stateful.state

    init {
        timeout.startObserving()
    }

    fun refreshPermissions() {
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            permissions.refresh()
        }
    }

    fun requestPairing() {
        if (isDeviceConnected(device.state.value)) return
        val current = state.value.connection as? AdbSetupConnection.NotConnected ?: return
        if (current.pairingRequest == AdbPairingRequest.Requesting) return
        val requestId = ++activeRequestId
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            val currentJob = currentCoroutineContext()[Job]
            stateful.update {
                val connection = connection as? AdbSetupConnection.NotConnected ?: return@update this
                if (connection.pairingRequest == AdbPairingRequest.Requesting) this
                else copy(connection = connection.copy(pairingRequest = AdbPairingRequest.Requesting))
            }
            var resolvedRequest: AdbPairingRequest = AdbPairingRequest.Idle
            try {
                val cancelOnConnect = launch(start = CoroutineStart.UNDISPATCHED) {
                    device.state.first(::isDeviceConnected)
                    currentJob?.cancel()
                }
                try {
                    permissions.refresh()
                } finally {
                    cancelOnConnect.cancel()
                }
                currentCoroutineContext().ensureActive()
                val connected = isDeviceConnected(device.state.value)
                val stillRequesting = (state.value.connection as? AdbSetupConnection.NotConnected)?.pairingRequest == AdbPairingRequest.Requesting
                if (activeRequestId == requestId && !connected && stillRequesting) {
                    val blocker = missingPairingPermission(permissions.state.value.missing)
                    if (blocker == null) {
                        pairingLauncher.start()
                    } else {
                        resolvedRequest = AdbPairingRequest.Blocked(blocker)
                    }
                }
            } finally {
                if (activeRequestId == requestId) {
                    val endConnected = isDeviceConnected(device.state.value)
                    val endMissing = permissions.state.value.missing
                    stateful.update {
                        val connection = connection as? AdbSetupConnection.NotConnected ?: return@update this
                        if (connection.pairingRequest != AdbPairingRequest.Requesting) return@update this
                        val next = if (endConnected) AdbPairingRequest.Idle else nextPairingRequest(resolvedRequest, endMissing)
                        copy(connection = connection.copy(pairingRequest = next))
                    }
                }
            }
        }
    }
}
