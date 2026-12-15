package com.zoffl.mybot.service

import com.zoffl.mybot.R
import com.zoffl.mybot.stateful.AppVisibility
import com.zoffl.mybot.stateful.AppVisibilityState
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.device.AdbSetupState
import com.zoffl.mybot.stateful.device.AndroidAdbSetup
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.stateful.device.DeviceState
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.projects.ProjectChatsState
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.ProviderState
import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.stateful
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

sealed interface SessionNotification {
    data object Hidden : SessionNotification
    data class Visible(val textResource: Int, val deviceActive: Boolean) : SessionNotification
}

private enum class SessionNotificationPhase { AppVisible, BackgroundWorking, BackgroundIdle }

private data class SessionNotificationSnapshot(
    val textResource: Int,
    val deviceActive: Boolean,
    val phase: SessionNotificationPhase,
    val visibilityRevision: Long,
)

class SessionNotificationTracker(
    private val session: ProjectChats,
    private val providerSessions: ProviderModelsClient,
    private val deviceControl: AndroidDeviceControl,
    private val adbSetup: AndroidAdbSetup,
    private val visibility: AppVisibility,
    dispatchers: AppDispatchers,
) {
    private val stateful: Stateful<SessionNotification> = stateful(
        scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate),
        initial = notificationFor(currentSnapshot()),
        reduce = { this },
        combined = emptyFlow<Unit>(),
    )
    val state: StateFlow<SessionNotification> = stateful.state

    suspend fun track(): Unit {
        coroutineScope {
            val latest = MutableStateFlow(currentSnapshot())
            val mirror = launch(start = CoroutineStart.UNDISPATCHED) {
                combine(
                    session.state,
                    providerSessions.state,
                    deviceControl.state,
                    adbSetup.state,
                    visibility.state,
                    ::sessionNotificationSnapshot,
                ).distinctUntilChanged().collect { snapshot ->
                    latest.value = snapshot
                    stateful.update {
                        if (this is SessionNotification.Visible && snapshot.phase != SessionNotificationPhase.AppVisible) {
                            SessionNotification.Visible(snapshot.textResource, snapshot.deviceActive)
                        } else {
                            this
                        }
                    }
                }
            }
            try {
                latest.map { it.phase to it.visibilityRevision }.distinctUntilChanged().collectLatest { (phase, _) ->
                    val snapshot = latest.value
                    when (phase) {
                        SessionNotificationPhase.AppVisible -> stateful.update { SessionNotification.Hidden }
                        SessionNotificationPhase.BackgroundWorking -> stateful.update {
                            SessionNotification.Visible(snapshot.textResource, snapshot.deviceActive)
                        }
                        SessionNotificationPhase.BackgroundIdle -> {
                            stateful.update { SessionNotification.Visible(snapshot.textResource, snapshot.deviceActive) }
                            delay(5.minutes)
                            stateful.update { SessionNotification.Hidden }
                        }
                    }
                }
            } finally {
                mirror.cancel()
            }
        }
    }

    private fun currentSnapshot(): SessionNotificationSnapshot = sessionNotificationSnapshot(
        session.state.value,
        providerSessions.state.value,
        deviceControl.state.value,
        adbSetup.state.value,
        visibility.state.value,
    )
}

private fun notificationFor(snapshot: SessionNotificationSnapshot): SessionNotification =
    if (snapshot.phase == SessionNotificationPhase.AppVisible) SessionNotification.Hidden
    else SessionNotification.Visible(snapshot.textResource, snapshot.deviceActive)

private fun sessionNotificationSnapshot(
    projects: ProjectChatsState,
    providers: ProviderState,
    device: DeviceState,
    adb: AdbSetupState,
    app: AppVisibilityState,
): SessionNotificationSnapshot {
    val deviceActive = when (device) {
        is Readiness.Ready -> device.state.active
        is Readiness.Partial -> device.state.active
        Readiness.Loading, Readiness.NotSetUp -> false
    }
    val providersWorking = when (providers) {
        is Readiness.Ready -> providers.state.working
        is Readiness.Partial -> providers.state.working
        Readiness.Loading -> true
        Readiness.NotSetUp -> false
    }
    val sessionsWorking = projects.lifecycle == ChatPhase.Starting ||
        projects.lifecycle == ChatPhase.Responding ||
        projects.lifecycle == ChatPhase.Finishing
    val textResource = when {
        deviceActive -> R.string.device_control_active
        projects.lifecycle == ChatPhase.Starting -> R.string.session_starting
        projects.lifecycle == ChatPhase.Responding || projects.lifecycle == ChatPhase.Finishing -> R.string.session_running
        providers is Readiness.Loading -> R.string.session_loading_providers
        providersWorking -> R.string.session_updating_providers
        adb.enabled && device is Readiness.Ready && device.state.connected -> R.string.device_control_connected
        adb.enabled -> R.string.device_control_connecting
        else -> R.string.session_idle
    }
    val phase = when {
        app.visible -> SessionNotificationPhase.AppVisible
        deviceActive || sessionsWorking || providersWorking -> SessionNotificationPhase.BackgroundWorking
        else -> SessionNotificationPhase.BackgroundIdle
    }
    return SessionNotificationSnapshot(textResource, deviceActive, phase, app.revision)
}
