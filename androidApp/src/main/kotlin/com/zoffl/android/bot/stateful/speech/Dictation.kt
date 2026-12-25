package com.zoffl.android.bot.stateful.speech

import com.zoffl.android.bot.R
import com.zoffl.android.bot.gateway.permissions.AppPermission
import com.zoffl.android.bot.gateway.permissions.AppPermissionState
import com.zoffl.android.bot.gateway.speech.SpeechEvent
import com.zoffl.android.bot.gateway.speech.SpeechGateway
import com.zoffl.android.bot.stateful.permissions.AppPermissions
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.UiText
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.handleFailure
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class DictationTranscript(val id: String, val text: String)

sealed interface DictationState {
    data class Idle(
        val error: UiText? = null,
        val transcript: DictationTranscript? = null,
        val microphoneGranted: Boolean = true,
        val owner: String? = null,
        val starting: Boolean = false,
    ) : DictationState

    data class Listening(
        val requestId: String,
        val microphoneGranted: Boolean = true,
        val owner: String? = null,
    ) : DictationState

    data class Finishing(
        val requestId: String,
        val microphoneGranted: Boolean = true,
        val owner: String? = null,
    ) : DictationState
}

private data class DictationInternals(
    val phase: DictationState,
    val startingRequestId: String? = null,
    val pendingCancelToken: String? = null,
    val pendingCancelOwner: String? = null,
)

private fun projectDictationState(internals: DictationInternals): DictationState = when (val phase = internals.phase) {
    is DictationState.Idle -> phase.copy(starting = internals.startingRequestId != null)
    is DictationState.Listening, is DictationState.Finishing -> phase
}

val DictationState.owner: String?
    get() = when (this) {
        is DictationState.Idle -> owner
        is DictationState.Listening -> owner
        is DictationState.Finishing -> owner
    }

val DictationState.error: UiText?
    get() = (this as? DictationState.Idle)?.error

val DictationState.microphoneGranted: Boolean
    get() = when (this) {
        is DictationState.Idle -> microphoneGranted
        is DictationState.Listening -> microphoneGranted
        is DictationState.Finishing -> microphoneGranted
    }

private fun applyMicrophonePermission(current: DictationState, snapshot: AppPermissionState): DictationState {
    val granted = AppPermission.Microphone !in snapshot.missing
    return when (current) {
        is DictationState.Idle -> current.copy(microphoneGranted = granted)
        is DictationState.Listening -> current.copy(microphoneGranted = granted)
        is DictationState.Finishing -> current.copy(microphoneGranted = granted)
    }
}

private fun activeRequestId(state: DictationState): String? = when (state) {
    is DictationState.Listening -> state.requestId
    is DictationState.Finishing -> state.requestId
    is DictationState.Idle -> null
}

private fun isActiveRequest(state: DictationState, requestId: String): Boolean =
    activeRequestId(state) == requestId

private fun matchesOwnerFilter(state: DictationState, owner: String?): Boolean =
    owner == null || state.owner == owner

class Dictation(
    private val gateway: SpeechGateway,
    private val permissions: AppPermissions,
    dispatchers: AppDispatchers,
) {
    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    private inner class DerivedDictationStateFlow : StateFlow<DictationState> {
        override val value: DictationState get() = projectDictationState(internals.value)
        override val replayCache: List<DictationState> get() = listOf(value)
        override suspend fun collect(collector: FlowCollector<DictationState>): Nothing {
            internals.map(::projectDictationState).distinctUntilChanged().collect(collector)
            awaitCancellation()
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate)
    private val operations = Mutex()
    private val internals = MutableStateFlow(
        DictationInternals(applyMicrophonePermission(DictationState.Idle(), permissions.state.value)),
    )
    val state: StateFlow<DictationState> = DerivedDictationStateFlow()

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            permissions.state.collect { snapshot ->
                internals.update { current ->
                    current.copy(phase = applyMicrophonePermission(current.phase, snapshot))
                }
            }
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            gateway.events.collect(::receive)
        }
    }

    private fun receive(event: SpeechEvent) {
        when (event) {
            SpeechEvent.EndOfSpeech -> receiveEndOfSpeech()
            is SpeechEvent.Transcript -> receiveTranscript(event)
            is SpeechEvent.Error -> receiveError(event)
        }
    }

    private fun receiveEndOfSpeech() {
        internals.update { current ->
            val phase = current.phase
            if (phase is DictationState.Listening) {
                current.copy(phase = DictationState.Finishing(phase.requestId, phase.microphoneGranted, phase.owner))
            } else {
                current
            }
        }
    }

    private fun receiveTranscript(event: SpeechEvent.Transcript) {
        internals.update { current ->
            val phase = current.phase
            val id = activeRequestId(phase) ?: return@update current
            DictationInternals(
                phase = DictationState.Idle(
                    error = event.error?.let(UiText::Literal),
                    transcript = DictationTranscript(id, event.text),
                    microphoneGranted = phase.microphoneGranted,
                    owner = phase.owner,
                ),
            )
        }
    }

    private fun receiveError(event: SpeechEvent.Error) {
        internals.update { current ->
            val phase = current.phase
            if (phase is DictationState.Idle) current else DictationInternals(
                phase = DictationState.Idle(
                    error = UiText.Literal(event.message),
                    microphoneGranted = phase.microphoneGranted,
                    owner = phase.owner,
                ),
            )
        }
    }

    suspend fun toggle(owner: String? = null) {
        operations.withLock {
            flushPendingGatewayCancelLocked()
            val current = internals.value.phase
            if (current is DictationState.Idle) startListeningLocked(owner)
            else stopIfListeningLocked(current, owner)
        }
    }

    private suspend fun stopIfListeningLocked(current: DictationState, owner: String?) {
        if (current is DictationState.Listening && matchesOwnerFilter(current, owner)) {
            stopListeningLocked(current.requestId)
        }
    }

    private suspend fun stopListeningLocked(requestId: String) {
        val after = internals.updateAndGet { current ->
            current.copy(phase = finishListeningState(current.phase, requestId))
        }
        if (!isFinishingRequest(after.phase, requestId)) return
        try {
            gateway.stop().handleFailure { message ->
                failFinishingRequest(requestId, message)
            }
        } catch (cancelled: CancellationException) {
            resetCancelledRequest(requestId)
            throw cancelled
        }
    }

    private fun finishListeningState(current: DictationState, requestId: String): DictationState =
        if (current is DictationState.Listening && current.requestId == requestId) {
            DictationState.Finishing(current.requestId, current.microphoneGranted, current.owner)
        } else {
            current
        }

    private fun isFinishingRequest(current: DictationState, requestId: String): Boolean =
        current is DictationState.Finishing && current.requestId == requestId

    private fun failFinishingRequest(requestId: String, message: String) {
        internals.update { current ->
            if (isFinishingRequest(current.phase, requestId)) {
                DictationInternals(
                    phase = DictationState.Idle(
                        error = UiText.Literal(message),
                        microphoneGranted = current.phase.microphoneGranted,
                        owner = current.phase.owner,
                    ),
                )
            } else {
                current
            }
        }
    }

    private fun releaseStartingRequest(requestId: String) {
        internals.update { current ->
            if (current.phase is DictationState.Idle && current.startingRequestId == requestId) {
                current.copy(startingRequestId = null)
            } else {
                current
            }
        }
    }

    private suspend fun resetCancelledRequest(requestId: String) {
        internals.update { current ->
            if (isActiveRequest(current.phase, requestId)) {
                DictationInternals(
                    phase = DictationState.Idle(
                        microphoneGranted = current.phase.microphoneGranted,
                        owner = current.phase.owner,
                    ),
                )
            } else {
                current
            }
        }
        withContext(NonCancellable) { gateway.cancel().handleFailure { } }
    }

    private suspend fun startListeningLocked(owner: String?) {
        val id = UUID.randomUUID().toString()
        if (!claimStartingRequest(id, owner)) return
        try {
            if (!checkSpeechAvailability(id, owner)) return
            if (!transitionToListening(id, owner)) return
            startGatewayListening(id)
        } finally {
            releaseStartingRequest(id)
        }
    }

    private fun claimStartingRequest(id: String, owner: String?): Boolean {
        val claimed = internals.updateAndGet { current ->
            if (canClaimStartingRequest(current)) {
                DictationInternals(
                    phase = DictationState.Idle(microphoneGranted = current.phase.microphoneGranted, owner = owner),
                    startingRequestId = id,
                )
            } else {
                current
            }
        }
        return claimed.phase is DictationState.Idle && claimed.startingRequestId == id
    }

    private fun canClaimStartingRequest(current: DictationInternals): Boolean {
        val phase = current.phase
        return phase is DictationState.Idle && phase.transcript == null && current.startingRequestId == null
    }

    private suspend fun checkSpeechAvailability(id: String, owner: String?): Boolean {
        val available = gateway.isAvailable().getOrElse { message ->
            failStartingRequest(id, UiText.Literal(message), owner)
            return false
        }
        if (available) return true
        failStartingRequest(id, UiText.Resource(R.string.dictation_error_unavailable), owner)
        return false
    }

    private fun transitionToListening(id: String, owner: String?): Boolean {
        val started = internals.updateAndGet { current -> applyListeningTransition(current, id, owner) }
        return (started.phase as? DictationState.Listening)?.requestId == id
    }

    private fun applyListeningTransition(current: DictationInternals, id: String, owner: String?): DictationInternals {
        if (current.phase !is DictationState.Idle || current.startingRequestId != id) return current
        val nextPhase = if (current.phase.microphoneGranted) {
            DictationState.Listening(id, microphoneGranted = true, owner = owner)
        } else {
            DictationState.Idle(
                error = UiText.Resource(R.string.dictation_error_grant_microphone),
                microphoneGranted = false,
                owner = owner,
            )
        }
        return DictationInternals(phase = nextPhase)
    }

    private suspend fun startGatewayListening(id: String) {
        try {
            gateway.start().handleFailure { message -> failActiveRequest(id, message) }
        } catch (cancelled: CancellationException) {
            resetCancelledRequest(id)
            throw cancelled
        }
    }

    private fun failActiveRequest(id: String, message: String) {
        internals.update { current ->
            if (isActiveRequest(current.phase, id)) {
                DictationInternals(
                    phase = DictationState.Idle(
                        error = UiText.Literal(message),
                        microphoneGranted = current.phase.microphoneGranted,
                        owner = current.phase.owner,
                    ),
                )
            } else {
                current
            }
        }
    }

    private fun failStartingRequest(requestId: String, error: UiText, owner: String?) {
        internals.update { current ->
            if (current.phase is DictationState.Idle && current.startingRequestId == requestId) {
                DictationInternals(
                    phase = DictationState.Idle(
                        error = error,
                        microphoneGranted = current.phase.microphoneGranted,
                        owner = owner,
                    ),
                )
            } else {
                current
            }
        }
    }

    private suspend fun flushPendingGatewayCancelLocked() {
        val current = internals.value
        val cancelToken = current.pendingCancelToken ?: return
        if (current.phase !is DictationState.Idle) return
        val cancelOwner = current.pendingCancelOwner
        gateway.cancel().handleFailure { message ->
            failPendingCancel(cancelToken, cancelOwner, message)
            return
        }
        clearPendingCancel(cancelToken)
    }

    private fun failPendingCancel(cancelToken: String, cancelOwner: String?, message: String) {
        internals.update { snapshot ->
            if (matchesPendingCancel(snapshot, cancelToken)) {
                DictationInternals(
                    phase = DictationState.Idle(
                        error = UiText.Literal(message),
                        microphoneGranted = snapshot.phase.microphoneGranted,
                        owner = cancelOwner,
                    ),
                )
            } else {
                snapshot
            }
        }
    }

    private fun clearPendingCancel(cancelToken: String) {
        internals.update { snapshot ->
            if (matchesPendingCancel(snapshot, cancelToken)) {
                snapshot.copy(pendingCancelToken = null, pendingCancelOwner = null)
            } else {
                snapshot
            }
        }
    }

    private fun matchesPendingCancel(snapshot: DictationInternals, cancelToken: String): Boolean =
        snapshot.phase is DictationState.Idle && snapshot.pendingCancelToken == cancelToken

    fun cancel(owner: String? = null) {
        val cancelToken = UUID.randomUUID().toString()
        internals.update { current ->
            val phase = current.phase
            if (!matchesOwnerFilter(phase, owner)) {
                current
            } else if (phase is DictationState.Listening || phase is DictationState.Finishing) {
                DictationInternals(
                    phase = DictationState.Idle(microphoneGranted = phase.microphoneGranted),
                    pendingCancelToken = cancelToken,
                    pendingCancelOwner = owner,
                )
            } else {
                DictationInternals(
                    phase = DictationState.Idle(microphoneGranted = phase.microphoneGranted),
                    pendingCancelToken = current.pendingCancelToken,
                    pendingCancelOwner = current.pendingCancelOwner,
                )
            }
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            operations.withLock { flushPendingGatewayCancelLocked() }
        }
    }

    fun consumeTranscript(id: String, owner: String? = null): Boolean {
        val previous = internals.getAndUpdate { current ->
            val phase = current.phase
            if (phase is DictationState.Idle && matchesConsumableTranscript(phase, id, owner)) {
                current.copy(phase = phase.copy(transcript = null))
            } else {
                current
            }
        }
        val prevPhase = previous.phase
        return prevPhase is DictationState.Idle && matchesConsumableTranscript(prevPhase, id, owner)
    }

    private fun matchesConsumableTranscript(phase: DictationState.Idle, id: String, owner: String?): Boolean =
        phase.transcript?.id == id && matchesOwnerFilter(phase, owner)
}
