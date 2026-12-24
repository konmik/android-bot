package com.zoffl.mybot.stateful.speech

import android.util.Log
import com.zoffl.mybot.R
import com.zoffl.mybot.gateway.permissions.AppPermission
import com.zoffl.mybot.gateway.permissions.AppPermissionState
import com.zoffl.mybot.gateway.speech.SpeechEvent
import com.zoffl.mybot.gateway.speech.SpeechGateway
import com.zoffl.mybot.stateful.permissions.AppPermissions
import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.UiText
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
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
        val startingRequestId: String? = null,
        val pendingCancelToken: String? = null,
        val pendingCancelOwner: String? = null,
    ) : DictationState

    data class Listening(
        val requestId: String,
        val error: UiText? = null,
        val microphoneGranted: Boolean = true,
        val owner: String? = null,
    ) : DictationState

    data class Finishing(
        val requestId: String,
        val error: UiText? = null,
        val microphoneGranted: Boolean = true,
        val owner: String? = null,
    ) : DictationState
}

val DictationState.owner: String?
    get() = when (this) {
        is DictationState.Idle -> owner
        is DictationState.Listening -> owner
        is DictationState.Finishing -> owner
    }

val DictationState.error: UiText?
    get() = when (this) {
        is DictationState.Idle -> error
        is DictationState.Listening -> error
        is DictationState.Finishing -> error
    }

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

private fun isActiveRequest(state: DictationState, requestId: String): Boolean = when (state) {
    is DictationState.Listening -> state.requestId == requestId
    is DictationState.Finishing -> state.requestId == requestId
    is DictationState.Idle -> false
}

private fun isOwnedBy(state: DictationState, owner: String?): Boolean =
    owner == null || state.owner == owner

class Dictation(
    private val gateway: SpeechGateway,
    private val permissions: AppPermissions,
    dispatchers: AppDispatchers,
) {
    private val exceptionHandler = CoroutineExceptionHandler { _, error ->
        Log.e("Dictation", "Unexpected dictation failure.", error)
    }
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate + exceptionHandler)
    private val operations = Mutex()
    private val mutableState = MutableStateFlow(applyMicrophonePermission(DictationState.Idle(), permissions.state.value))
    val state: StateFlow<DictationState> = mutableState.asStateFlow()

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            permissions.state.collect { snapshot ->
                mutableState.update { current -> applyMicrophonePermission(current, snapshot) }
            }
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            gateway.events.collect(::receive)
        }
    }

    private fun receive(event: SpeechEvent) {
        when (event) {
            SpeechEvent.EndOfSpeech -> mutableState.update { current ->
                if (current is DictationState.Listening) {
                    DictationState.Finishing(current.requestId, current.error, current.microphoneGranted, current.owner)
                } else {
                    current
                }
            }
            is SpeechEvent.Transcript -> mutableState.update { current ->
                val id = when (current) {
                    is DictationState.Listening -> current.requestId
                    is DictationState.Finishing -> current.requestId
                    is DictationState.Idle -> return@update current
                }
                DictationState.Idle(
                    error = event.error?.let(UiText::Literal) ?: current.error,
                    transcript = DictationTranscript(id, event.text),
                    microphoneGranted = current.microphoneGranted,
                    owner = current.owner,
                )
            }
            is SpeechEvent.Error -> mutableState.update { current ->
                if (current is DictationState.Idle) current else DictationState.Idle(
                    error = UiText.Literal(event.message),
                    microphoneGranted = current.microphoneGranted,
                    owner = current.owner,
                )
            }
        }
    }

    suspend fun toggle(owner: String? = null) {
        operations.withLock {
            flushPendingGatewayCancelLocked()
            val current = mutableState.value
            if (current is DictationState.Idle) startListeningLocked(owner)
            else stopIfListeningLocked(current, owner)
        }
    }

    private suspend fun stopIfListeningLocked(current: DictationState, owner: String?) {
        if (current is DictationState.Listening && isOwnedBy(current, owner)) {
            stopListeningLocked(current.requestId)
        }
    }

    private suspend fun stopListeningLocked(requestId: String) {
        val after = mutableState.updateAndGet { current -> finishListeningState(current, requestId) }
        if (!isFinishingRequest(after, requestId)) return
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
            DictationState.Finishing(current.requestId, current.error, current.microphoneGranted, current.owner)
        } else {
            current
        }

    private fun isFinishingRequest(current: DictationState, requestId: String): Boolean =
        current is DictationState.Finishing && current.requestId == requestId

    private fun failFinishingRequest(requestId: String, message: String) {
        mutableState.update { current ->
            if (isFinishingRequest(current, requestId)) {
                DictationState.Idle(error = UiText.Literal(message), microphoneGranted = current.microphoneGranted, owner = current.owner)
            } else {
                current
            }
        }
    }

    private fun releaseStartingRequest(requestId: String) {
        mutableState.update { current ->
            if (current is DictationState.Idle && current.startingRequestId == requestId) {
                current.copy(startingRequestId = null)
            } else {
                current
            }
        }
    }

    private suspend fun resetCancelledRequest(requestId: String) {
        mutableState.update { current ->
            if (isActiveRequest(current, requestId)) {
                DictationState.Idle(microphoneGranted = current.microphoneGranted, owner = current.owner)
            } else {
                current
            }
        }
        withContext(NonCancellable) { gateway.cancel().handleFailure { } }
    }

    private suspend fun startListeningLocked(owner: String?) {
        val id = UUID.randomUUID().toString()
        val claimed = mutableState.updateAndGet { current ->
            if (current is DictationState.Idle && current.transcript == null && current.startingRequestId == null) {
                DictationState.Idle(microphoneGranted = current.microphoneGranted, owner = owner, startingRequestId = id)
            } else {
                current
            }
        }
        if ((claimed as? DictationState.Idle)?.startingRequestId != id) return
        try {
            val available = gateway.isAvailable().getOrElse { message ->
                mutableState.update { current ->
                    if (current is DictationState.Idle && current.startingRequestId == id) {
                        DictationState.Idle(error = UiText.Literal(message), microphoneGranted = current.microphoneGranted, owner = owner)
                    } else {
                        current
                    }
                }
                return
            }
            if (!available) {
                mutableState.update { current ->
                    if (current is DictationState.Idle && current.startingRequestId == id) {
                        DictationState.Idle(
                            error = UiText.Resource(R.string.dictation_error_unavailable),
                            microphoneGranted = current.microphoneGranted,
                            owner = owner,
                        )
                    } else {
                        current
                    }
                }
                return
            }
            val started = mutableState.updateAndGet { current ->
                if (current is DictationState.Idle && current.startingRequestId == id) {
                    if (!current.microphoneGranted) {
                        DictationState.Idle(
                            error = UiText.Resource(R.string.dictation_error_grant_microphone),
                            microphoneGranted = false,
                            owner = owner,
                        )
                    } else {
                        DictationState.Listening(id, microphoneGranted = true, owner = owner)
                    }
                } else {
                    current
                }
            }
            if ((started as? DictationState.Listening)?.requestId != id) return
            try {
                gateway.start().handleFailure { message ->
                    mutableState.update { current ->
                        if (isActiveRequest(current, id)) {
                            DictationState.Idle(error = UiText.Literal(message), microphoneGranted = current.microphoneGranted, owner = current.owner)
                        } else {
                            current
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                resetCancelledRequest(id)
                throw cancelled
            }
        } finally {
            releaseStartingRequest(id)
        }
    }

    private suspend fun flushPendingGatewayCancelLocked() {
        val idle = mutableState.value as? DictationState.Idle ?: return
        val cancelToken = idle.pendingCancelToken ?: return
        val cancelOwner = idle.pendingCancelOwner
        gateway.cancel().handleFailure { message ->
            mutableState.update { current ->
                if (current is DictationState.Idle && current.pendingCancelToken == cancelToken) {
                    DictationState.Idle(error = UiText.Literal(message), microphoneGranted = current.microphoneGranted, owner = cancelOwner)
                } else {
                    current
                }
            }
            return
        }
        mutableState.update { current ->
            if (current is DictationState.Idle && current.pendingCancelToken == cancelToken) {
                current.copy(pendingCancelToken = null, pendingCancelOwner = null)
            } else {
                current
            }
        }
    }

    fun cancel(owner: String? = null) {
        val cancelToken = UUID.randomUUID().toString()
        mutableState.update { current ->
            if (!isOwnedBy(current, owner)) {
                current
            } else if (current is DictationState.Listening || current is DictationState.Finishing) {
                DictationState.Idle(
                    microphoneGranted = current.microphoneGranted,
                    pendingCancelToken = cancelToken,
                    pendingCancelOwner = owner,
                )
            } else {
                val idle = current as DictationState.Idle
                DictationState.Idle(
                    microphoneGranted = current.microphoneGranted,
                    pendingCancelToken = idle.pendingCancelToken,
                    pendingCancelOwner = idle.pendingCancelOwner,
                )
            }
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            operations.withLock { flushPendingGatewayCancelLocked() }
        }
    }

    fun consumeTranscript(id: String, owner: String? = null): Boolean {
        val previous = mutableState.getAndUpdate { current ->
            if (current is DictationState.Idle && current.transcript?.id == id && isOwnedBy(current, owner)) {
                current.copy(transcript = null)
            } else {
                current
            }
        }
        return previous is DictationState.Idle && previous.transcript?.id == id && isOwnedBy(previous, owner)
    }
}
