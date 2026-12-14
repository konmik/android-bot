package com.zoffl.mybot.stateful.speech

import com.zoffl.mybot.gateway.speech.SpeechEvent
import com.zoffl.mybot.gateway.speech.SpeechGateway
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch

enum class DictationPhase { Idle, Listening, Finishing }

data class DictationTranscript(val id: String, val text: String)

data class DictationState(
    val phase: DictationPhase = DictationPhase.Idle,
    val error: String? = null,
    val transcript: DictationTranscript? = null,
)

private data class DictationControlState(
    val phase: DictationPhase = DictationPhase.Idle,
    val requestId: String? = null,
    val error: String? = null,
    val transcript: DictationTranscript? = null,
    val enabled: Boolean = true,
    val resumed: Boolean = false,
)

class Dictation(private val gateway: SpeechGateway) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val control = MutableStateFlow(DictationControlState())
    private val mutableState = MutableStateFlow(DictationState())
    val state: StateFlow<DictationState> = mutableState.asStateFlow()

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            gateway.events.collect(::receive)
        }
    }

    private fun updateControl(transform: (DictationControlState) -> DictationControlState): DictationControlState =
        control.updateAndGet(transform).also { next ->
            mutableState.value = DictationState(next.phase, next.error, next.transcript)
        }

    private fun receive(event: SpeechEvent) {
        when (event) {
            is SpeechEvent.EndOfSpeech -> updateControl { current ->
                if (current.phase == DictationPhase.Listening && current.requestId == event.requestId) {
                    current.copy(phase = DictationPhase.Finishing)
                } else current
            }
            is SpeechEvent.Transcript -> updateControl { current ->
                if (current.phase != DictationPhase.Idle && current.requestId == event.requestId) {
                    current.copy(
                        phase = DictationPhase.Idle,
                        requestId = null,
                        transcript = DictationTranscript(event.requestId, event.text),
                        error = event.error ?: current.error,
                    )
                } else current
            }
            is SpeechEvent.Error -> updateControl { current ->
                if (current.phase != DictationPhase.Idle && current.requestId == event.requestId) {
                    current.copy(phase = DictationPhase.Idle, requestId = null, error = event.message)
                } else current
            }
        }
    }

    fun setEnabled(value: Boolean) {
        updateControl { it.copy(enabled = value) }
        if (!value) cancel()
    }

    fun setResumed(value: Boolean) {
        updateControl { it.copy(resumed = value) }
        if (!value) cancel()
    }

    fun toggle(hasPermission: Boolean) {
        val current = control.value
        if (!current.enabled || !current.resumed) return
        when (current.phase) {
            DictationPhase.Idle -> {
                val available = gateway.isAvailable().getOrElse {
                    updateControl { state -> state.copy(error = it) }
                    return
                }
                if (!available) {
                    updateControl { it.copy(error = "Offline dictation is not available on this device.") }
                    return
                }
                if (!hasPermission) {
                    updateControl { it.copy(error = "Grant microphone access on the main screen to use dictation.") }
                    return
                }
                val requestId = UUID.randomUUID().toString()
                updateControl { it.copy(phase = DictationPhase.Listening, requestId = requestId, error = null, transcript = null) }
                gateway.start(requestId).handleFailure { message ->
                    updateControl { state ->
                        if (state.requestId == requestId) state.copy(phase = DictationPhase.Idle, requestId = null, error = message)
                        else state
                    }
                }
            }
            DictationPhase.Listening -> {
                val requestId = current.requestId ?: return
                updateControl { it.copy(phase = DictationPhase.Finishing) }
                gateway.stop(requestId).handleFailure { message ->
                    updateControl { state ->
                        if (state.requestId == requestId) state.copy(phase = DictationPhase.Idle, requestId = null, error = message)
                        else state
                    }
                }
            }
            DictationPhase.Finishing -> Unit
        }
    }

    fun cancel() {
        val wasActive = control.value.phase != DictationPhase.Idle
        updateControl { it.copy(phase = DictationPhase.Idle, requestId = null, transcript = null) }
        if (wasActive) {
            gateway.cancel().handleFailure { message ->
                updateControl { it.copy(error = message) }
            }
        }
    }

    fun consumeTranscript(id: String): Boolean {
        var consumed = false
        updateControl { current ->
            if (current.transcript?.id != id) current
            else {
                consumed = true
                current.copy(transcript = null)
            }
        }
        return consumed
    }
}
