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

data class DictationTranscript(val id: String, val text: String)

sealed interface DictationState {
    data class Idle(
        val error: UiText? = null,
        val transcript: DictationTranscript? = null,
        val microphoneGranted: Boolean = true,
        val consumeToken: String? = null,
    ) : DictationState
    data class Listening(val requestId: String, val error: UiText? = null, val microphoneGranted: Boolean = true) : DictationState
    data class Finishing(val requestId: String, val error: UiText? = null, val microphoneGranted: Boolean = true) : DictationState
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

class Dictation(
    private val gateway: SpeechGateway,
    private val permissions: AppPermissions,
    dispatchers: AppDispatchers,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate)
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
                if (this is DictationState.Listening) DictationState.Finishing(requestId, error, microphoneGranted) else this
            }
            is SpeechEvent.Transcript -> stateful.update {
                val id = when (this) {
                    is DictationState.Listening -> requestId
                    is DictationState.Finishing -> requestId
                    is DictationState.Idle -> return@update this
                }
                DictationState.Idle(error = event.error?.let(UiText::Literal) ?: error, transcript = DictationTranscript(id, event.text), microphoneGranted = microphoneGranted)
            }
            is SpeechEvent.Error -> stateful.update {
                if (this is DictationState.Idle) this else DictationState.Idle(error = UiText.Literal(event.message), microphoneGranted = microphoneGranted)
            }
        }
    }

    suspend fun toggle() {
        val current = state.value
        if (current is DictationState.Idle) startListening()
        else stopIfListening(current)
    }

    private suspend fun stopIfListening(current: DictationState) {
        if (current is DictationState.Listening) stopListening(current.requestId)
    }

    private suspend fun stopListening(requestId: String) {
        stateful.update { finishListeningState(this, requestId) }
        if (!isFinishingRequest(state.value, requestId)) return
        stopGatewayForRequest(requestId)
    }

    private suspend fun stopGatewayForRequest(requestId: String) {
        gateway.stop().handleFailure { message ->
            failFinishingRequest(requestId, message)
        }
    }

    private fun finishListeningState(current: DictationState, requestId: String): DictationState {
        if (current !is DictationState.Listening) return current
        return finishMatchingListening(current, requestId)
    }

    private fun finishMatchingListening(current: DictationState.Listening, requestId: String): DictationState =
        if (current.requestId == requestId) {
            DictationState.Finishing(current.requestId, current.error, current.microphoneGranted)
        } else {
            current
        }

    private fun isFinishingRequest(current: DictationState, requestId: String): Boolean {
        if (current !is DictationState.Finishing) return false
        return matchesRequestId(current.requestId, requestId)
    }

    private fun matchesRequestId(actual: String, expected: String): Boolean = actual == expected

    private fun failFinishingRequest(requestId: String, message: String) {
        stateful.update { failFinishingState(this, requestId, message) }
    }

    private fun failFinishingState(current: DictationState, requestId: String, message: String): DictationState {
        if (!isFinishingRequest(current, requestId)) return current
        return DictationState.Idle(error = UiText.Literal(message), microphoneGranted = current.microphoneGranted)
    }

    private suspend fun startListening() {
        val available = gateway.isAvailable().getOrElse { message ->
            stateful.update { if (this is DictationState.Idle) copy(error = UiText.Literal(message)) else this }
            return
        }
        if (!available) {
            stateful.update { if (this is DictationState.Idle) copy(error = UiText.Resource(R.string.dictation_error_unavailable)) else this }
            return
        }
        if (!state.value.microphoneGranted) {
            stateful.update { if (this is DictationState.Idle) copy(error = UiText.Resource(R.string.dictation_error_grant_microphone)) else this }
            return
        }
        val id = UUID.randomUUID().toString()
        stateful.update {
            if (this is DictationState.Idle) DictationState.Listening(id, microphoneGranted = microphoneGranted) else this
        }
        val after = state.value
        if (after !is DictationState.Listening || after.requestId != id) return
        gateway.start().handleFailure { message ->
            stateful.update {
                if (this is DictationState.Listening && requestId == id) DictationState.Idle(error = UiText.Literal(message), microphoneGranted = microphoneGranted) else this
            }
        }
    }

    fun cancel() {
        val wasActive = state.value !is DictationState.Idle
        stateful.update { DictationState.Idle(microphoneGranted = microphoneGranted) }
        if (wasActive) {
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                gateway.cancel().handleFailure { message ->
                    stateful.update { if (this is DictationState.Idle) copy(error = UiText.Literal(message)) else this }
                }
            }
        }
    }

    fun consumeTranscript(id: String): Boolean {
        val token = UUID.randomUUID().toString()
        stateful.update {
            if (this is DictationState.Idle && transcript?.id == id) {
                copy(transcript = null, consumeToken = token)
            } else {
                this
            }
        }
        return (state.value as? DictationState.Idle)?.consumeToken == token
    }
}
