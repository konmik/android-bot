package com.zoffl.mybot.stateful.speech

import android.util.Log
import com.zoffl.mybot.di.MainDispatcher
import com.zoffl.mybot.gateway.permissions.AppPermission
import com.zoffl.mybot.gateway.speech.SpeechEvent
import com.zoffl.mybot.gateway.speech.SpeechGateway
import com.zoffl.mybot.stateful.permissions.AppPermissions
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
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
    mainDispatcher: MainDispatcher,
) {
    private val scope = CoroutineScope(SupervisorJob() + mainDispatcher)
    private val mutableState = MutableStateFlow<DictationState>(DictationState.Idle())
    val state: StateFlow<DictationState> = mutableState.asStateFlow()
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
            SpeechEvent.EndOfSpeech -> mutableState.update { current ->
                if (current is DictationState.Listening) DictationState.Finishing(current.requestId, current.error) else current
            }
            is SpeechEvent.Transcript -> mutableState.update { current ->
                val id = when (current) {
                    is DictationState.Listening -> current.requestId
                    is DictationState.Finishing -> current.requestId
                    is DictationState.Idle -> return@update current
                }
                DictationState.Idle(error = event.error ?: current.error, transcript = DictationTranscript(id, event.text))
            }
            is SpeechEvent.Error -> mutableState.update { current ->
                if (current is DictationState.Idle) current else DictationState.Idle(error = event.message)
            }
        }
    }

    suspend fun toggle() {
        when (val current = mutableState.value) {
            is DictationState.Idle -> startListening()
            is DictationState.Listening -> {
                val previous = mutableState.getAndUpdate { state ->
                    if (state is DictationState.Listening && state.requestId == current.requestId) {
                        DictationState.Finishing(state.requestId, state.error)
                    } else state
                }
                if (previous !is DictationState.Listening || previous.requestId != current.requestId) return
                gateway.stop().handleFailure { message ->
                    mutableState.update { state ->
                        if (state is DictationState.Finishing && state.requestId == current.requestId) DictationState.Idle(error = message) else state
                    }
                }
            }
            is DictationState.Finishing -> Unit
        }
    }

    private suspend fun startListening() {
        val available = gateway.isAvailable().getOrElse { message ->
            mutableState.update { if (it is DictationState.Idle) it.copy(error = message) else it }
            return
        }
        if (!available) {
            mutableState.update { if (it is DictationState.Idle) it.copy(error = "Offline dictation is not available on this device.") else it }
            return
        }
        if (!microphoneGranted) {
            mutableState.update { if (it is DictationState.Idle) it.copy(error = "Grant microphone access on the main screen to use dictation.") else it }
            return
        }
        val requestId = UUID.randomUUID().toString()
        val previous = mutableState.getAndUpdate { state ->
            if (state is DictationState.Idle) DictationState.Listening(requestId) else state
        }
        if (previous !is DictationState.Idle) return
        gateway.start().handleFailure { message ->
            mutableState.update { state ->
                if (state is DictationState.Listening && state.requestId == requestId) DictationState.Idle(error = message) else state
            }
        }
    }

    fun cancel() {
        val previous = mutableState.getAndUpdate { DictationState.Idle() }
        if (previous !is DictationState.Idle) {
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                gateway.cancel().handleFailure { message ->
                    mutableState.update { if (it is DictationState.Idle) it.copy(error = message) else it }
                }
            }
        }
    }

    fun consumeTranscript(id: String): Boolean {
        val previous = mutableState.getAndUpdate { current ->
            if (current is DictationState.Idle && current.transcript?.id == id) current.copy(transcript = null) else current
        }
        return previous is DictationState.Idle && previous.transcript?.id == id
    }
}
