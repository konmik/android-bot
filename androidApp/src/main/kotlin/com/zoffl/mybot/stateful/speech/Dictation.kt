package com.zoffl.mybot.stateful.speech

import com.zoffl.mybot.gateway.permissions.AppPermission
import com.zoffl.mybot.gateway.speech.SpeechEvent
import com.zoffl.mybot.gateway.speech.SpeechGateway
import com.zoffl.mybot.stateful.permissions.AppPermissions
import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.stateful
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch

data class DictationTranscript(val id: String, val text: String)

sealed interface DictationState {
    val error: String?
    data class Idle(override val error: String? = null, val transcript: DictationTranscript? = null) : DictationState
    data class Listening(val requestId: String, override val error: String? = null) : DictationState
    data class Finishing(val requestId: String, override val error: String? = null) : DictationState
}

class Dictation(
    private val gateway: SpeechGateway,
    private val permissions: AppPermissions,
    dispatchers: AppDispatchers,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate)
    private val stateful: Stateful<DictationState> = stateful(
        scope = scope,
        initial = DictationState.Idle(),
        reduce = { this },
        combined = emptyFlow<Unit>(),
    )
    val state: StateFlow<DictationState> = stateful.state
    @Volatile private var microphoneGranted = AppPermission.Microphone !in permissions.state.value.missing

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            permissions.state.collect { snapshot ->
                microphoneGranted = AppPermission.Microphone !in snapshot.missing
            }
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            gateway.events.collect(::receive)
        }
    }

    private fun receive(event: SpeechEvent) {
        when (event) {
            SpeechEvent.EndOfSpeech -> stateful.update {
                if (this is DictationState.Listening) DictationState.Finishing(requestId, error) else this
            }
            is SpeechEvent.Transcript -> stateful.update {
                val id = when (this) {
                    is DictationState.Listening -> requestId
                    is DictationState.Finishing -> requestId
                    is DictationState.Idle -> return@update this
                }
                DictationState.Idle(error = event.error ?: error, transcript = DictationTranscript(id, event.text))
            }
            is SpeechEvent.Error -> stateful.update {
                if (this is DictationState.Idle) this else DictationState.Idle(error = event.message)
            }
        }
    }

    suspend fun toggle() {
        when (val current = state.value) {
            is DictationState.Idle -> startListening()
            is DictationState.Listening -> {
                var transitioned = false
                stateful.update {
                    if (this is DictationState.Listening && requestId == current.requestId) {
                        transitioned = true
                        DictationState.Finishing(requestId, error)
                    } else {
                        transitioned = false
                        this
                    }
                }
                if (!transitioned) return
                gateway.stop().handleFailure { message ->
                    stateful.update {
                        if (this is DictationState.Finishing && requestId == current.requestId) DictationState.Idle(error = message) else this
                    }
                }
            }
            is DictationState.Finishing -> Unit
        }
    }

    private suspend fun startListening() {
        val available = gateway.isAvailable().getOrElse { message ->
            stateful.update { if (this is DictationState.Idle) copy(error = message) else this }
            return
        }
        if (!available) {
            stateful.update { if (this is DictationState.Idle) copy(error = "Offline dictation is not available on this device.") else this }
            return
        }
        if (!microphoneGranted) {
            stateful.update { if (this is DictationState.Idle) copy(error = "Grant microphone access on the main screen to use dictation.") else this }
            return
        }
        val id = UUID.randomUUID().toString()
        var started = false
        stateful.update {
            if (this is DictationState.Idle) {
                started = true
                DictationState.Listening(id)
            } else {
                started = false
                this
            }
        }
        if (!started) return
        gateway.start().handleFailure { message ->
            stateful.update {
                if (this is DictationState.Listening && requestId == id) DictationState.Idle(error = message) else this
            }
        }
    }

    fun cancel() {
        var wasActive = false
        stateful.update {
            wasActive = this !is DictationState.Idle
            DictationState.Idle()
        }
        if (wasActive) {
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                gateway.cancel().handleFailure { message ->
                    stateful.update { if (this is DictationState.Idle) copy(error = message) else this }
                }
            }
        }
    }

    fun consumeTranscript(id: String): Boolean {
        var consumed = false
        stateful.update {
            if (this is DictationState.Idle && transcript?.id == id) {
                consumed = true
                copy(transcript = null)
            } else {
                consumed = false
                this
            }
        }
        return consumed
    }
}
