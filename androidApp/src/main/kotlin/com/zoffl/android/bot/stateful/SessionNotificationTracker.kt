package com.zoffl.android.bot.stateful

import com.zoffl.android.bot.stateful.chat.ChatPhase
import com.zoffl.android.bot.stateful.device.AndroidDeviceControl
import com.zoffl.android.bot.stateful.device.DeviceState
import com.zoffl.android.bot.stateful.projects.ProjectChats
import com.zoffl.android.bot.stateful.projects.ProjectChatsState
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.stateful.settings.ProviderModelsClient
import com.zoffl.android.bot.stateful.settings.ProviderState
import com.zoffl.android.bot.stateful.settings.working
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Stateful
import com.zoffl.android.bot.util.stateful
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.transformLatest

sealed interface SessionNotification {
    data object Hidden : SessionNotification
    data object Idle : SessionNotification
    data class Working(val deviceActive: Boolean) : SessionNotification
}

private data class SessionNotificationInput(
    val notification: SessionNotification,
    val visibilityRevision: Long,
)

@OptIn(ExperimentalCoroutinesApi::class)
class SessionNotificationTracker(
    session: ProjectChats,
    providerSessions: ProviderModelsClient,
    deviceControl: AndroidDeviceControl,
    visibility: AppVisibility,
    dispatchers: AppDispatchers,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate)
    private val stateful: Stateful<SessionNotification> = stateful(
        scope = scope,
        initial = computeSessionNotification(
            session.state.value,
            providerSessions.state.value,
            deviceControl.state.value,
            visibility.state.value,
        ),
        reduce = { next -> next },
        combined = combine(
            session.state,
            providerSessions.state,
            deviceControl.state,
            visibility.state,
            ::computeNotificationInput,
        ).distinctUntilChanged().transformLatest { input ->
            emit(input.notification)
            if (input.notification == SessionNotification.Idle) {
                delay(5.minutes)
                emit(SessionNotification.Hidden)
            }
        },
    )
    val state: StateFlow<SessionNotification> = stateful.state
}

private val WORKING_CHAT_PHASES = setOf(ChatPhase.Starting, ChatPhase.Responding, ChatPhase.Finishing)

private fun computeNotificationInput(
    projects: ProjectChatsState,
    providers: ProviderState,
    device: DeviceState,
    app: AppVisibilityState,
): SessionNotificationInput = SessionNotificationInput(
    notification = computeSessionNotification(projects, providers, device, app),
    visibilityRevision = app.revision,
)

private fun computeSessionNotification(
    projects: ProjectChatsState,
    providers: ProviderState,
    device: DeviceState,
    app: AppVisibilityState,
): SessionNotification =
    if (app.visible) SessionNotification.Hidden
    else backgroundSessionNotification(isDeviceActive(device), projects, providers)

private fun backgroundSessionNotification(
    deviceActive: Boolean,
    projects: ProjectChatsState,
    providers: ProviderState,
): SessionNotification =
    if (isSessionWorking(deviceActive, projects, providers)) SessionNotification.Working(deviceActive)
    else SessionNotification.Idle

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

private fun isSessionWorking(deviceActive: Boolean, projects: ProjectChatsState, providers: ProviderState): Boolean =
    deviceActive || (projects.lifecycle in WORKING_CHAT_PHASES) || isProvidersWorking(providers)
