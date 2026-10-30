package com.zoffl.mybot.ui.chat

import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.captureResult
import com.zoffl.mybot.result.handleFailure
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

interface DictationRecognizer {
    fun start(listener: RecognitionListener): Result<Unit, String>
    fun stop(): Result<Unit, String>
    fun cancel(): Result<Unit, String>
    fun destroy(): Result<Unit, String>
}

data class DictationCallbacks(
    val context: Context,
    val onTranscript: (String) -> Unit,
    val onBusy: (Boolean) -> Unit,
    val onError: (String) -> Unit,
)

class AndroidDictationRecognizer(private val context: Context) : DictationRecognizer {
    private var recognizer: SpeechRecognizer? = null

    override fun start(listener: RecognitionListener): Result<Unit, String> = captureResult("Could not start offline dictation.") {
        val recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(context).also { this.recognizer = it }
        recognizer.setRecognitionListener(listener)
        recognizer.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
            putExtra(RecognizerIntent.EXTRA_ENABLE_FORMATTING, RecognizerIntent.FORMATTING_OPTIMIZE_QUALITY)
        })
    }

    override fun stop(): Result<Unit, String> = captureResult("Could not finish dictation.") { val current = recognizer; if (current != null) current.stopListening() }
    override fun cancel(): Result<Unit, String> = captureResult("Could not cancel dictation.") { val current = recognizer; if (current != null) current.cancel() }
    override fun destroy(): Result<Unit, String> = captureResult("Could not finish dictation.") {
        val current = recognizer
        try { if (current != null) current.destroy() } finally { recognizer = null }
    }
}

sealed interface DictationState {
    data object Idle : DictationState
    data object AwaitingPermission : DictationState
    data object Listening : DictationState
    data object Finishing : DictationState
}

private sealed interface DictationOperation {
    data object Idle : DictationOperation
    data class AwaitingPermission(val request: Any, val granted: Boolean = false) : DictationOperation
    data class Listening(val request: Any, val recognizer: DictationRecognizer) : DictationOperation
    data class Finishing(val request: Any, val recognizer: DictationRecognizer) : DictationOperation
}

class DictationSession(
    private val available: () -> Boolean,
    private val createRecognizer: () -> DictationRecognizer,
    private val onTranscript: (String) -> Unit,
    private val onBusy: (Boolean) -> Unit,
    private val onError: (String) -> Unit,
) {
    private var operation: DictationOperation = DictationOperation.Idle
    private val mutableState = MutableStateFlow<DictationState>(DictationState.Idle)
    val state = mutableState.asStateFlow()
    private var enabled = true
    private var resumed = false

    fun setEnabled(value: Boolean) {
        enabled = value
        if (!value) cancel()
    }

    fun setResumed(value: Boolean) {
        resumed = value
        if (!value && operation !is DictationOperation.AwaitingPermission) cancel()
        val pending = operation as? DictationOperation.AwaitingPermission
        if (value && pending?.granted == true) start(pending.request)
    }

    @IgnorableReturnValue
    fun toggle(hasPermission: Boolean): Any? {
        if (!enabled || !resumed) return null
        when (val current = operation) {
            DictationOperation.Idle -> {
                try {
                    if (!available()) {
                        onError("Offline dictation is not available on this device.")
                        return null
                    }
                } catch (_: RuntimeException) {
                    onError("Could not check offline dictation availability.")
                    return null
                }
                val request = Any()
                changeState(DictationOperation.AwaitingPermission(request, hasPermission))
                if (hasPermission) start(request) else return request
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
        return null
    }

    fun permissionResult(request: Any, granted: Boolean) {
        val pending = operation as? DictationOperation.AwaitingPermission ?: return
        if (pending.request !== request) return
        if (!granted) {
            changeState(DictationOperation.Idle)
            onError("Allow microphone access to use dictation.")
        } else {
            changeState(pending.copy(granted = true))
            if (resumed) start(request)
        }
    }

    fun cancel() {
        val recognizer = when (val current = operation) {
            is DictationOperation.Listening -> current.recognizer
            is DictationOperation.Finishing -> current.recognizer
            else -> null
        }
        changeState(DictationOperation.Idle)
        recognizer?.cancel()?.handleFailure { onError(it) }
        recognizer?.destroy()?.handleFailure { onError(it) }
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
                    if (text.isNullOrEmpty()) onError("No speech was recognized. Try again.")
                    else onTranscript(text)
                }
            }).handleFailure { fail(request, it) }
        } catch (_: RuntimeException) {
            if (matches(request)) fail(request, "Could not start offline dictation.")
            else {
                changeState(DictationOperation.Idle)
                onError("Could not start offline dictation.")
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
        onError(message)
    }

    private fun finish() {
        val recognizer = when (val current = operation) {
            is DictationOperation.Listening -> current.recognizer
            is DictationOperation.Finishing -> current.recognizer
            else -> null
        }
        changeState(DictationOperation.Idle)
        recognizer?.destroy()?.handleFailure { onError(it) }
    }

    private fun changeState(next: DictationOperation) {
        val busy = operation != DictationOperation.Idle
        operation = next
        mutableState.value = when (next) {
            DictationOperation.Idle -> DictationState.Idle
            is DictationOperation.AwaitingPermission -> DictationState.AwaitingPermission
            is DictationOperation.Listening -> DictationState.Listening
            is DictationOperation.Finishing -> DictationState.Finishing
        }
        if (busy != (next != DictationOperation.Idle)) onBusy(next != DictationOperation.Idle)
    }
}
