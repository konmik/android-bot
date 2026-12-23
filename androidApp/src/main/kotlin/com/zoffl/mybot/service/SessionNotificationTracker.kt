package com.zoffl.mybot.service

import com.zoffl.mybot.R
import com.zoffl.mybot.stateful.AppVisibility
import com.zoffl.mybot.stateful.AppVisibilityState
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.stateful.device.DeviceState
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.projects.ProjectChatsState
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import com.zoffl.mybot.stateful.settings.ProviderState
import com.zoffl.mybot.stateful.settings.working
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
    data class Hidden(
        val phase: SessionNotificationPhase = SessionNotificationPhase.AppVisible,
        val visibilityRevision: Long = 0L,
    ) : SessionNotification

    data class Visible(
        val textResource: Int,
        val deviceActive: Boolean,
        val phase: SessionNotificationPhase = SessionNotificationPhase.BackgroundWorking,
        val visibilityRevision: Long = 0L,
    ) : SessionNotification
}

val SessionNotification.phase: SessionNotificationPhase
    get() = when (this) {
        is SessionNotification.Hidden -> phase
        is SessionNotification.Visible -> phase
    }

val SessionNotification.visibilityRevision: Long
    get() = when (this) {
        is SessionNotification.Hidden -> visibilityRevision
        is SessionNotification.Visible -> visibilityRevision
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
                visibility.state.value,
            ),
        ),
        reduce = { snapshot -> reduceNotification(this, snapshot) },
        combined = combine(
            session.state,
            providerSessions.state,
            deviceControl.state,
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
                stateful.update { dismissIdleNotification(this, revision) }
            }
    }
}

private fun reduceNotification(current: SessionNotification?, snapshot: SessionNotificationSnapshot): SessionNotification =
    when (snapshot.phase) {
        SessionNotificationPhase.AppVisible -> SessionNotification.Hidden(snapshot.phase, snapshot.visibilityRevision)
        SessionNotificationPhase.BackgroundWorking -> visibleNotification(snapshot)
        SessionNotificationPhase.BackgroundIdle -> reduceIdleNotification(current, snapshot)
    }

private fun reduceIdleNotification(current: SessionNotification?, snapshot: SessionNotificationSnapshot): SessionNotification =
    if (isDismissedIdle(current, snapshot.visibilityRevision)) {
        SessionNotification.Hidden(snapshot.phase, snapshot.visibilityRevision)
    } else {
        visibleNotification(snapshot)
    }

private fun isDismissedIdle(current: SessionNotification?, revision: Long): Boolean =
    current is SessionNotification.Hidden &&
        current.phase == SessionNotificationPhase.BackgroundIdle &&
        current.visibilityRevision == revision

private fun visibleNotification(snapshot: SessionNotificationSnapshot): SessionNotification.Visible =
    SessionNotification.Visible(
        snapshot.textResource,
        snapshot.deviceActive,
        snapshot.phase,
        snapshot.visibilityRevision,
    )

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

private fun dismissIdleNotification(current: SessionNotification, revision: Long): SessionNotification =
    if (shouldDismissIdleNotification(current, revision)) {
        SessionNotification.Hidden(current.phase, current.visibilityRevision)
    } else {
        current
    }

private fun shouldDismissIdleNotification(current: SessionNotification, revision: Long): Boolean {
    if (current !is SessionNotification.Visible) return false
    return matchesIdleRevision(current, revision)
}

private fun matchesIdleRevision(current: SessionNotification.Visible, revision: Long): Boolean {
    if (current.phase != SessionNotificationPhase.BackgroundIdle) return false
    return isMatchingRevision(current.visibilityRevision, revision)
}

private fun isMatchingRevision(actual: Long, expected: Long): Boolean =
    actual == expected
