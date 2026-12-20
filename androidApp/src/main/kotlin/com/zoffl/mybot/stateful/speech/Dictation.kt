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
import kotlinx.coroutines.launch

data class DictationTranscript(val id: String, val text: String)

sealed interface DictationState {
    data class Idle(
        val error: String? = null,
        val transcript: DictationTranscript? = null,
        val microphoneGranted: Boolean = true,
        val consumeToken: String? = null,
    ) : DictationState
    data class Listening(val requestId: String, val error: String? = null, val microphoneGranted: Boolean = true) : DictationState
    data class Finishing(val requestId: String, val error: String? = null, val microphoneGranted: Boolean = true) : DictationState
}

val DictationState.error: String?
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
                DictationState.Idle(error = event.error ?: error, transcript = DictationTranscript(id, event.text), microphoneGranted = microphoneGranted)
            }
            is SpeechEvent.Error -> stateful.update {
                if (this is DictationState.Idle) this else DictationState.Idle(error = event.message, microphoneGranted = microphoneGranted)
            }
        }
    }

    suspend fun toggle() {
        when (val current = state.value) {
            is DictationState.Idle -> startListening()
            is DictationState.Listening -> {
                stateful.update {
                    if (this is DictationState.Listening && requestId == current.requestId) {
                        DictationState.Finishing(requestId, error, microphoneGranted)
                    } else {
                        this
                    }
                }
                val after = state.value
                if (after !is DictationState.Finishing || after.requestId != current.requestId) return
                gateway.stop().handleFailure { message ->
                    stateful.update {
                        if (this is DictationState.Finishing && requestId == current.requestId) DictationState.Idle(error = message, microphoneGranted = microphoneGranted) else this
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
        if (!state.value.microphoneGranted) {
            stateful.update { if (this is DictationState.Idle) copy(error = "Grant microphone access on the main screen to use dictation.") else this }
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
                if (this is DictationState.Listening && requestId == id) DictationState.Idle(error = message, microphoneGranted = microphoneGranted) else this
            }
        }
    }

    fun cancel() {
        val wasActive = state.value !is DictationState.Idle
        stateful.update { DictationState.Idle(microphoneGranted = microphoneGranted) }
        if (wasActive) {
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                gateway.cancel().handleFailure { message ->
                    stateful.update { if (this is DictationState.Idle) copy(error = message) else this }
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
