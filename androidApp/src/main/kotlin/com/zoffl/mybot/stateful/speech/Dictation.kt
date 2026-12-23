package com.zoffl.mybot.stateful.speech

import com.zoffl.mybot.R
import com.zoffl.mybot.gateway.permissions.AppPermission
import com.zoffl.mybot.gateway.speech.SpeechEvent
import com.zoffl.mybot.gateway.speech.SpeechGateway
import com.zoffl.mybot.stateful.permissions.AppPermissions
import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.UiText
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.stateful
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class DictationTranscript(val id: String, val text: String)

sealed interface DictationState {
    data class Idle(
        val error: UiText? = null,
        val transcript: DictationTranscript? = null,
        val microphoneGranted: Boolean = true,
        val consumeToken: String? = null,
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
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate)
    private val operations = Mutex()
    private val stateful: Stateful<DictationState> = stateful(
        scope = scope,
        initial = DictationState.Idle(microphoneGranted = AppPermission.Microphone !in permissions.state.value.missing),
        reduce = { snapshot ->
            val granted = AppPermission.Microphone !in snapshot.missing
            when (this) {
                is DictationState.Idle -> copy(microphoneGranted = granted)
                is DictationState.Listening -> copy(microphoneGranted = granted)
                is DictationState.Finishing -> copy(microphoneGranted = granted)
            }
        },
        combined = permissions.state,
    )
    val state: StateFlow<DictationState> = stateful.state

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            gateway.events.collect(::receive)
        }
    }

    private fun receive(event: SpeechEvent) {
        when (event) {
            SpeechEvent.EndOfSpeech -> stateful.update {
                if (this is DictationState.Listening) DictationState.Finishing(requestId, error, microphoneGranted, owner) else this
            }
            is SpeechEvent.Transcript -> stateful.update {
                val id = when (this) {
                    is DictationState.Listening -> requestId
                    is DictationState.Finishing -> requestId
                    is DictationState.Idle -> return@update this
                }
                DictationState.Idle(
                    error = event.error?.let(UiText::Literal) ?: error,
                    transcript = DictationTranscript(id, event.text),
                    microphoneGranted = microphoneGranted,
                    owner = owner,
                )
            }
            is SpeechEvent.Error -> stateful.update {
                if (this is DictationState.Idle) this else DictationState.Idle(
                    error = UiText.Literal(event.message),
                    microphoneGranted = microphoneGranted,
                    owner = owner,
                )
            }
        }
    }

    suspend fun toggle(owner: String? = null) {
        operations.withLock {
            flushPendingGatewayCancelLocked()
            val current = state.value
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
        stateful.update { finishListeningState(this, requestId) }
        if (!isFinishingRequest(state.value, requestId)) return
        gateway.stop().handleFailure { message ->
            failFinishingRequest(requestId, message)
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
        stateful.update {
            if (isFinishingRequest(this, requestId)) {
                DictationState.Idle(error = UiText.Literal(message), microphoneGranted = microphoneGranted, owner = owner)
            } else {
                this
            }
        }
    }

    private fun releaseStartingRequest(requestId: String) {
        stateful.update {
            if (this is DictationState.Idle && startingRequestId == requestId) {
                copy(startingRequestId = null)
            } else {
                this
            }
        }
    }

    private suspend fun startListeningLocked(owner: String?) {
        val id = UUID.randomUUID().toString()
        stateful.update {
            if (this is DictationState.Idle && transcript == null && startingRequestId == null) {
                DictationState.Idle(microphoneGranted = microphoneGranted, owner = owner, startingRequestId = id)
            } else {
                this
            }
        }
        val claimed = (state.value as? DictationState.Idle)?.startingRequestId == id
        if (!claimed) return
        try {
            val available = gateway.isAvailable().getOrElse { message ->
                stateful.update {
                    if (this is DictationState.Idle && startingRequestId == id) {
                        DictationState.Idle(error = UiText.Literal(message), microphoneGranted = microphoneGranted, owner = owner)
                    } else {
                        this
                    }
                }
                return
            }
            if (!available) {
                stateful.update {
                    if (this is DictationState.Idle && startingRequestId == id) {
                        DictationState.Idle(error = UiText.Resource(R.string.dictation_error_unavailable), microphoneGranted = microphoneGranted, owner = owner)
                    } else {
                        this
                    }
                }
                return
            }
            stateful.update {
                if (this is DictationState.Idle && startingRequestId == id) {
                    if (!microphoneGranted) {
                        DictationState.Idle(error = UiText.Resource(R.string.dictation_error_grant_microphone), microphoneGranted = false, owner = owner)
                    } else {
                        DictationState.Listening(id, microphoneGranted = true, owner = owner)
                    }
                } else {
                    this
                }
            }
            if ((state.value as? DictationState.Listening)?.requestId != id) return
            gateway.start().handleFailure { message ->
                stateful.update {
                    if (isActiveRequest(this, id)) {
                        DictationState.Idle(error = UiText.Literal(message), microphoneGranted = microphoneGranted, owner = this.owner)
                    } else {
                        this
                    }
                }
            }
        } finally {
            releaseStartingRequest(id)
        }
    }

    private suspend fun flushPendingGatewayCancelLocked() {
        val idle = state.value as? DictationState.Idle ?: return
        val cancelToken = idle.pendingCancelToken ?: return
        val cancelOwner = idle.pendingCancelOwner
        gateway.cancel().handleFailure { message ->
            stateful.update {
                if (this is DictationState.Idle && pendingCancelToken == cancelToken) {
                    DictationState.Idle(error = UiText.Literal(message), microphoneGranted = microphoneGranted, owner = cancelOwner)
                } else {
                    this
                }
            }
            return
        }
        stateful.update {
            if (this is DictationState.Idle && pendingCancelToken == cancelToken) {
                copy(pendingCancelToken = null, pendingCancelOwner = null)
            } else {
                this
            }
        }
    }

    fun cancel(owner: String? = null) {
        val cancelToken = UUID.randomUUID().toString()
        stateful.update {
            if (!isOwnedBy(this, owner)) {
                this
            } else if (this is DictationState.Listening || this is DictationState.Finishing) {
                DictationState.Idle(
                    microphoneGranted = microphoneGranted,
                    pendingCancelToken = cancelToken,
                    pendingCancelOwner = owner,
                )
            } else {
                val idle = this as DictationState.Idle
                DictationState.Idle(
                    microphoneGranted = microphoneGranted,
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
        val token = UUID.randomUUID().toString()
        stateful.update {
            if (this is DictationState.Idle && transcript?.id == id && isOwnedBy(this, owner)) {
                copy(transcript = null, consumeToken = token)
            } else {
                this
            }
        }
        return (state.value as? DictationState.Idle)?.consumeToken == token
    }
}
