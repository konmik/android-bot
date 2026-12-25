package com.zoffl.android.bot.service

import com.zoffl.android.bot.R
import com.zoffl.android.bot.stateful.AppVisibility
import com.zoffl.android.bot.stateful.AppVisibilityState
import com.zoffl.android.bot.stateful.chat.ChatPhase
import com.zoffl.android.bot.stateful.device.AndroidDeviceControl
import com.zoffl.android.bot.stateful.device.DeviceState
import com.zoffl.android.bot.stateful.projects.ProjectChats
import com.zoffl.android.bot.stateful.projects.ProjectChatsState
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.stateful.settings.ProviderModelsClient
import com.zoffl.android.bot.stateful.settings.ProviderState
import com.zoffl.android.bot.stateful.settings.working
import com.zoffl.android.bot.util.Stateful
import com.zoffl.android.bot.util.stateful
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.transformLatest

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

@OptIn(ExperimentalCoroutinesApi::class)
class SessionNotificationTracker(
    scope: CoroutineScope,
    session: ProjectChats,
    providerSessions: ProviderModelsClient,
    deviceControl: AndroidDeviceControl,
    visibility: AppVisibility,
) {
    private val stateful: Stateful<SessionNotification> = stateful(
        scope = scope,
        initial = initialNotification(
            sessionNotificationSnapshot(
                session.state.value,
                providerSessions.state.value,
                deviceControl.state.value,
                visibility.state.value,
            ),
        ),
        reduce = { next -> next },
        combined = combine(
            session.state,
            providerSessions.state,
            deviceControl.state,
            visibility.state,
            ::sessionNotificationSnapshot,
        ).distinctUntilChanged().transformLatest { snapshot ->
            when (snapshot.phase) {
                SessionNotificationPhase.AppVisible -> emit(SessionNotification.Hidden)
                SessionNotificationPhase.BackgroundWorking -> emit(
                    SessionNotification.Visible(snapshot.textResource, snapshot.deviceActive),
                )
                SessionNotificationPhase.BackgroundIdle -> {
                    emit(SessionNotification.Visible(snapshot.textResource, snapshot.deviceActive))
                    delay(5.minutes)
                    emit(SessionNotification.Hidden)
                }
            }
        },
    )
    val state: StateFlow<SessionNotification> = stateful.state
}

private fun initialNotification(snapshot: SessionNotificationSnapshot): SessionNotification =
    when (snapshot.phase) {
        SessionNotificationPhase.AppVisible -> SessionNotification.Hidden
        SessionNotificationPhase.BackgroundWorking,
        SessionNotificationPhase.BackgroundIdle -> SessionNotification.Visible(snapshot.textResource, snapshot.deviceActive)
    }

private fun sessionNotificationSnapshot(
    projects: ProjectChatsState,
    providers: ProviderState,
    device: DeviceState,
    app: AppVisibilityState,
): SessionNotificationSnapshot {
    val deviceActive = isDeviceActive(device)
    val working = isSessionWorking(deviceActive, projects, providers)
    val textResource = if (working) R.string.session_working else R.string.session_idle
    val phase = notificationPhase(app.visible, working)
    return SessionNotificationSnapshot(textResource, deviceActive, phase, app.revision)
}

private fun isDeviceActive(device: DeviceState): Boolean = when (device) {
    is Readiness.Ready -> device.state.active
    is Readiness.Partial -> device.state.active
    else -> false
}

private fun isProvidersWorking(providers: ProviderState): Boolean = when (providers) {
    is Readiness.Ready -> providers.state.working
    is Readiness.Partial -> providers.state.working
    Readiness.Loading -> true
    else -> false
}

private fun isProjectsWorking(projects: ProjectChatsState): Boolean =
    projects.lifecycle == ChatPhase.Starting ||
        projects.lifecycle == ChatPhase.Responding ||
        projects.lifecycle == ChatPhase.Finishing

private fun isSessionWorking(deviceActive: Boolean, projects: ProjectChatsState, providers: ProviderState): Boolean =
    deviceActive || isProjectsWorking(projects) || isProvidersWorking(providers)

private fun notificationPhase(appVisible: Boolean, working: Boolean): SessionNotificationPhase = when {
    appVisible -> SessionNotificationPhase.AppVisible
    working -> SessionNotificationPhase.BackgroundWorking
    else -> SessionNotificationPhase.BackgroundIdle
}
