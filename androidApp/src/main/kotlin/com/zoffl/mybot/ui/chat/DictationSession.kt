package com.zoffl.mybot.ui.chat

import com.zoffl.mybot.util.handleFailure
import android.content.Context
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.SpeechRecognizer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.Flow
import com.zoffl.mybot.gateway.speech.AndroidDictationRecognizer

enum class DictationPhase { Idle, Listening, Finishing }

data class DictationState(val phase: DictationPhase = DictationPhase.Idle, val error: String? = null) {
    val recognitionInProgress: Boolean get() = phase != DictationPhase.Idle
}

data class DictationTranscript(val text: String)

private sealed interface DictationOperation {
    data object Idle : DictationOperation
    data class Listening(val request: Any, val recognizer: AndroidDictationRecognizer) : DictationOperation
    data class Finishing(val request: Any, val recognizer: AndroidDictationRecognizer) : DictationOperation
}



class DictationSessions(context: Context) {
    private val applicationContext = context.applicationContext
    fun create() = DictationSession(
        available = { SpeechRecognizer.isOnDeviceRecognitionAvailable(applicationContext) },
        createRecognizer = { AndroidDictationRecognizer(applicationContext) },
    )
}

class DictationSession(
    private val available: () -> Boolean,
    private val createRecognizer: () -> AndroidDictationRecognizer,
) {
    private var operation: DictationOperation = DictationOperation.Idle
    private val mutableState = MutableStateFlow(DictationState())
    val state = mutableState.asStateFlow()
    private val pendingTranscripts = Channel<DictationTranscript>(Channel.UNLIMITED)
    val transcripts: Flow<DictationTranscript> = pendingTranscripts.receiveAsFlow()
    private var enabled = true
    private var resumed = false

    fun setEnabled(value: Boolean) {
        enabled = value
        if (!value) cancel()
    }

    fun setResumed(value: Boolean) {
        resumed = value
        if (!value) cancel()
    }

    fun toggle(hasPermission: Boolean) {
        if (!enabled || !resumed) return
        when (val current = operation) {
            DictationOperation.Idle -> {
                try {
                    if (!available()) {
                        reportError("Offline dictation is not available on this device.")
                        return
                    }
                } catch (_: RuntimeException) {
                    reportError("Could not check offline dictation availability.")
                    return
                }
                if (!hasPermission) {
                    reportError("Grant microphone access on the main screen to use dictation.")
                    return
                }
                start(Any())
            }
            is DictationOperation.Listening -> {
                changeState(DictationOperation.Finishing(current.request, current.recognizer))
                try {
                    current.recognizer.stop().handleFailure { fail(current.request, it) }
                } catch (_: RuntimeException) {
                    fail(current.request, "Could not finish dictation.")
                }
            }
            else -> Unit
        }
    }

    fun cancel() {
        val recognizer = when (val current = operation) {
            is DictationOperation.Listening -> current.recognizer
            is DictationOperation.Finishing -> current.recognizer
            else -> null
        }
        changeState(DictationOperation.Idle)
        recognizer?.cancel()?.handleFailure { reportError(it) }
        recognizer?.destroy()?.handleFailure { reportError(it) }
    }

    private fun start(request: Any) {
        try {
            val recognizer = createRecognizer()
            changeState(DictationOperation.Listening(request, recognizer))
            recognizer.start(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}

                override fun onEndOfSpeech() {
                    val current = operation as? DictationOperation.Listening ?: return
                    if (current.request === request) changeState(DictationOperation.Finishing(request, recognizer))
                }

                override fun onError(error: Int) {
                    fail(request, when (error) {
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Allow microphone access to use dictation."
                        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED -> "Offline dictation does not support this language."
                        SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "Download the offline speech language in Android settings."
                        SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No speech was recognized. Try again."
                        SpeechRecognizer.ERROR_AUDIO -> "Could not record from the microphone."
                        else -> "Offline dictation failed. Try again."
                    })
                }

                override fun onResults(results: Bundle?) {
                    if (!matches(request)) return
                    val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()
                    finish()
                    if (text.isNullOrEmpty()) reportError("No speech was recognized. Try again.")
                    else pendingTranscripts.trySend(DictationTranscript(text))
                }
            }).handleFailure { fail(request, it) }
        } catch (_: RuntimeException) {
            if (matches(request)) fail(request, "Could not start offline dictation.")
            else {
                changeState(DictationOperation.Idle)
                reportError("Could not start offline dictation.")
            }
        }
    }

    private fun matches(request: Any): Boolean = when (val current = operation) {
        is DictationOperation.Listening -> current.request === request
        is DictationOperation.Finishing -> current.request === request
        else -> false
    }

    private fun fail(request: Any, message: String) {
        if (!matches(request)) return
        finish()
        reportError(message)
    }

    private fun finish() {
        val recognizer = when (val current = operation) {
            is DictationOperation.Listening -> current.recognizer
            is DictationOperation.Finishing -> current.recognizer
            else -> null
        }
        changeState(DictationOperation.Idle)
        recognizer?.destroy()?.handleFailure { reportError(it) }
    }

    private fun reportError(message: String) {
        mutableState.value = mutableState.value.copy(error = message)
    }

    private fun changeState(next: DictationOperation) {
        val starting = operation == DictationOperation.Idle && next != DictationOperation.Idle
        operation = next
        mutableState.value = DictationState(
            phase = when (next) {
                DictationOperation.Idle -> DictationPhase.Idle
                is DictationOperation.Listening -> DictationPhase.Listening
                is DictationOperation.Finishing -> DictationPhase.Finishing
            },
            error = if (starting) null else mutableState.value.error,
        )
    }
}
