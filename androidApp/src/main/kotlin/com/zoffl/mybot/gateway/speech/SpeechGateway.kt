package com.zoffl.mybot.gateway.speech

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.content.ContextCompat
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.handleFailure
import java.util.Locale
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow

sealed interface SpeechEvent {
    data class EndOfSpeech(val requestId: String) : SpeechEvent
    data class Transcript(val requestId: String, val text: String, val error: String? = null) : SpeechEvent
    data class Error(val requestId: String, val message: String) : SpeechEvent
}

fun speechErrorMessage(error: Int): String = when (error) {
    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Allow microphone access to use dictation."
    SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED -> "Offline dictation does not support this language."
    SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "Download the offline speech language in Android settings."
    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No speech was recognized. Try again."
    SpeechRecognizer.ERROR_AUDIO -> "Could not record from the microphone."
    else -> "Offline dictation failed. Try again."
}

fun extractSpeechTranscript(results: Bundle?): String? =
    results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }

class SpeechGateway(context: Context) {
    private val applicationContext = context.applicationContext
    private var activeRequestId: String? = null
    private var recognizer: SpeechRecognizer? = null
    private val eventStream = MutableSharedFlow<SpeechEvent>(extraBufferCapacity = 64)
    val events: Flow<SpeechEvent> = eventStream.asSharedFlow()

    fun isAvailable(): Result<Boolean, String> =
        captureResult("Could not check offline dictation availability.") {
            SpeechRecognizer.isOnDeviceRecognitionAvailable(applicationContext)
        }

    fun hasMicrophonePermission(): Boolean =
        ContextCompat.checkSelfPermission(applicationContext, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    fun start(requestId: String): Result<Unit, String> {
        cancel().handleFailure { }
        val result = captureResult("Could not start offline dictation.") {
            val current = SpeechRecognizer.createOnDeviceSpeechRecognizer(applicationContext)
            recognizer = current
            activeRequestId = requestId
            current.setRecognitionListener(listenerFor(requestId))
            current.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
                putExtra(RecognizerIntent.EXTRA_ENABLE_FORMATTING, RecognizerIntent.FORMATTING_OPTIMIZE_QUALITY)
            })
        }
        if (result is Result.Failure) {
            activeRequestId = null
            destroyRecognizer()
        }
        return result
    }

    fun stop(requestId: String): Result<Unit, String> {
        if (activeRequestId != requestId) return Result.Success(Unit)
        val current = recognizer ?: return Result.Success(Unit)
        val result = captureResult("Could not finish dictation.") { current.stopListening() }
        if (result is Result.Failure) {
            activeRequestId = null
            destroyRecognizer()
        }
        return result
    }

    fun cancel(): Result<Unit, String> {
        activeRequestId = null
        val current = recognizer ?: return Result.Success(Unit)
        recognizer = null
        val cancelled = captureResult("Could not cancel dictation.") { current.cancel() }
        val destroyed = captureResult("Could not finish dictation.") { current.destroy() }
        return when {
            cancelled is Result.Failure -> cancelled
            destroyed is Result.Failure -> destroyed
            else -> Result.Success(Unit)
        }
    }

    private fun destroyRecognizer(): Result<Unit, String> {
        val current = recognizer ?: return Result.Success(Unit)
        recognizer = null
        return captureResult("Could not finish dictation.") { current.destroy() }
    }

    private fun listenerFor(requestId: String): RecognitionListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onPartialResults(partialResults: Bundle?) {}
        override fun onEvent(eventType: Int, params: Bundle?) {}

        override fun onEndOfSpeech() {
            if (activeRequestId == requestId) eventStream.tryEmit(SpeechEvent.EndOfSpeech(requestId))
        }

        override fun onError(error: Int) {
            if (activeRequestId != requestId) return
            activeRequestId = null
            destroyRecognizer()
            eventStream.tryEmit(SpeechEvent.Error(requestId, speechErrorMessage(error)))
        }

        override fun onResults(results: Bundle?) {
            if (activeRequestId != requestId) return
            activeRequestId = null
            val cleanupError = (destroyRecognizer() as? Result.Failure)?.error
            val text = extractSpeechTranscript(results)
            if (text == null) {
                eventStream.tryEmit(SpeechEvent.Error(requestId, "No speech was recognized. Try again."))
            } else {
                eventStream.tryEmit(SpeechEvent.Transcript(requestId, text, cleanupError))
            }
        }
    }
}
