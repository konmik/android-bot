package com.zoffl.mybot.app.gateway.pi

import com.zoffl.mybot.app.BuildConfig
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update

sealed interface PiNotificationState {
    data object Hidden : PiNotificationState
    data object Visible : PiNotificationState
}

sealed interface PiHostPhase {
    data object Starting : PiHostPhase
    data object Ready : PiHostPhase
    data class Unavailable(val error: String) : PiHostPhase
}

data class PiHostActivityState(
    val phase: PiHostPhase = PiHostPhase.Starting,
    val busyDirectories: Set<String> = emptySet(),
    val activityRevision: Long = 0L,
)

class PiHostStatusStore {
    private val mutableState = MutableStateFlow(PiHostActivityState())
    val state: StateFlow<PiHostActivityState> = mutableState.asStateFlow()

    fun resetForStart() {
        mutableState.update { PiHostActivityState() }
    }

    fun tryMarkReady(): Boolean {
        val previous = mutableState.getAndUpdate { current ->
            if (current.phase is PiHostPhase.Starting) current.copy(phase = PiHostPhase.Ready) else current
        }
        return previous.phase is PiHostPhase.Starting
    }

    fun recordActivity() {
        mutableState.update { current ->
            if (current.phase is PiHostPhase.Unavailable) current
            else current.copy(activityRevision = current.activityRevision + 1L)
        }
    }

    fun recordSessionBusy(directory: String, busy: Boolean) {
        mutableState.update { current ->
            if (current.phase is PiHostPhase.Unavailable) {
                current
            } else {
                val updated = if (busy) current.busyDirectories + directory else current.busyDirectories - directory
                current.copy(busyDirectories = updated, activityRevision = current.activityRevision + 1L)
            }
        }
    }

    fun tryMarkUnavailable(error: String): Boolean {
        val previous = mutableState.getAndUpdate { current ->
            if (current.phase is PiHostPhase.Unavailable) current
            else PiHostActivityState(phase = PiHostPhase.Unavailable(error))
        }
        return previous.phase !is PiHostPhase.Unavailable
    }
}

class PiProcessNotificationTracker(
    private val hostStatus: PiHostStatusStore,
) {
    private val mutableState = MutableStateFlow(notificationStateFor(hostStatus.state.value))
    val state: StateFlow<PiNotificationState> = mutableState.asStateFlow()

    suspend fun trackNotificationVisibility() {
        hostStatus.state.collectLatest { status ->
            mutableState.update { notificationStateFor(status) }
            if (status.phase is PiHostPhase.Ready && status.busyDirectories.isEmpty()) {
                delay(BuildConfig.PI_PROCESS_INACTIVITY_TIMEOUT_SECONDS.seconds)
                mutableState.update { PiNotificationState.Hidden }
            }
        }
    }
}

private fun notificationStateFor(status: PiHostActivityState): PiNotificationState =
    if (status.phase is PiHostPhase.Unavailable) PiNotificationState.Hidden else PiNotificationState.Visible
