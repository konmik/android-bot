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
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

enum class SessionNotificationPhase { AppVisible, BackgroundWorking, BackgroundIdle }

sealed interface SessionNotification {
    val phase: SessionNotificationPhase
    val visibilityRevision: Long

    data class Hidden(
        override val phase: SessionNotificationPhase = SessionNotificationPhase.AppVisible,
        override val visibilityRevision: Long = 0L,
    ) : SessionNotification

    data class Visible(
        val textResource: Int,
        val deviceActive: Boolean,
        override val phase: SessionNotificationPhase = SessionNotificationPhase.BackgroundWorking,
        override val visibilityRevision: Long = 0L,
    ) : SessionNotification
}

private data class SessionNotificationSnapshot(
    val textResource: Int,
    val deviceActive: Boolean,
    val phase: SessionNotificationPhase,
    val visibilityRevision: Long,
)

class SessionNotificationTracker(
    session: ProjectChats,
    providerSessions: ProviderModelsClient,
    deviceControl: AndroidDeviceControl,
    adbSetup: AndroidAdbSetup,
    visibility: AppVisibility,
    dispatchers: AppDispatchers,
) {
    private val stateful: Stateful<SessionNotification> = stateful(
        scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate),
        initial = reduceNotification(
            null,
            sessionNotificationSnapshot(
                session.state.value,
                providerSessions.state.value,
                deviceControl.state.value,
                adbSetup.state.value,
                visibility.state.value,
            ),
        ),
        reduce = { snapshot -> reduceNotification(this, snapshot) },
        combined = combine(
            session.state,
            providerSessions.state,
            deviceControl.state,
            adbSetup.state,
            visibility.state,
            ::sessionNotificationSnapshot,
        ),
    )
    val state: StateFlow<SessionNotification> = stateful.state

    suspend fun track() {
        state
            .map { notification ->
                if (notification is SessionNotification.Visible && notification.phase == SessionNotificationPhase.BackgroundIdle) {
                    notification.visibilityRevision
                } else {
                    null
                }
            }
            .distinctUntilChanged()
            .collectLatest { revision ->
                if (revision == null) return@collectLatest
                delay(5.minutes)
                stateful.update {
                    if (this is SessionNotification.Visible && phase == SessionNotificationPhase.BackgroundIdle && visibilityRevision == revision) {
                        SessionNotification.Hidden(phase, visibilityRevision)
                    } else {
                        this
                    }
                }
            }
    }
}

private fun reduceNotification(current: SessionNotification?, snapshot: SessionNotificationSnapshot): SessionNotification =
    when (snapshot.phase) {
        SessionNotificationPhase.AppVisible -> SessionNotification.Hidden(snapshot.phase, snapshot.visibilityRevision)
        SessionNotificationPhase.BackgroundWorking -> SessionNotification.Visible(
            snapshot.textResource,
            snapshot.deviceActive,
            snapshot.phase,
            snapshot.visibilityRevision,
        )
        SessionNotificationPhase.BackgroundIdle -> {
            if (current is SessionNotification.Hidden &&
                current.phase == SessionNotificationPhase.BackgroundIdle &&
                current.visibilityRevision == snapshot.visibilityRevision
            ) {
                SessionNotification.Hidden(snapshot.phase, snapshot.visibilityRevision)
            } else {
                SessionNotification.Visible(
                    snapshot.textResource,
                    snapshot.deviceActive,
                    snapshot.phase,
                    snapshot.visibilityRevision,
                )
            }
        }
    }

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
