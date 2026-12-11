package com.zoffl.mybot.app.gateway.pi

import com.zoffl.mybot.app.BuildConfig
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

sealed interface PiNotificationState {
    data object Hidden : PiNotificationState
    data class Visible(val activity: PiNotificationActivity) : PiNotificationState
}

enum class PiNotificationActivity { Starting, Working, Idle }

sealed interface PiHostPhase {
    data object Starting : PiHostPhase
    data object Ready : PiHostPhase
    data class Unavailable(val error: String) : PiHostPhase
}

data class PiHostActivityState(
    val phase: PiHostPhase = PiHostPhase.Starting,
    val busyDirectories: Set<String> = emptySet(),
    val appVisible: Boolean = false,
    val workRevision: Long = 0L,
    val visibilityRevision: Long = 0L,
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

    fun setAppVisible(visible: Boolean) {
        mutableState.update { current ->
            if (current.phase is PiHostPhase.Unavailable || current.appVisible == visible) current
            else current.copy(appVisible = visible, visibilityRevision = current.visibilityRevision + 1L)
        }
    }

    fun recordSessionBusy(directory: String, busy: Boolean) {
        mutableState.update { current ->
            if (current.phase is PiHostPhase.Unavailable) {
                current
            } else {
                val updated = if (busy) current.busyDirectories + directory else current.busyDirectories - directory
                val started = busy && directory !in current.busyDirectories
                current.copy(busyDirectories = updated, workRevision = current.workRevision + if (started) 1L else 0L)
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
        hostStatus.state.map { Triple(notificationStateFor(it), it.workRevision, it.visibilityRevision) }
            .distinctUntilChanged().collectLatest { (notification, _, _) ->
                mutableState.update { notification }
                if (notification == PiNotificationState.Visible(PiNotificationActivity.Idle)) {
                    delay(BuildConfig.PI_PROCESS_INACTIVITY_TIMEOUT_SECONDS.seconds)
                    mutableState.update { PiNotificationState.Hidden }
                }
            }
    }
}

private fun notificationStateFor(status: PiHostActivityState): PiNotificationState =
    if (status.appVisible || status.phase is PiHostPhase.Unavailable) PiNotificationState.Hidden
    else PiNotificationState.Visible(piNotificationActivity(status))

fun piNotificationActivity(status: PiHostActivityState): PiNotificationActivity = when {
    status.phase is PiHostPhase.Starting -> PiNotificationActivity.Starting
    status.busyDirectories.isNotEmpty() -> PiNotificationActivity.Working
    else -> PiNotificationActivity.Idle
}
