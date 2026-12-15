package com.zoffl.mybot.gateway.speech

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.handleFailure
import java.util.Locale
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.withContext

sealed interface SpeechEvent {
    data object EndOfSpeech : SpeechEvent
    data class Transcript(val text: String, val error: String? = null) : SpeechEvent
    data class Error(val message: String) : SpeechEvent
}

class SpeechGateway(context: Context, private val dispatchers: AppDispatchers) {
    private val applicationContext = context.applicationContext
    private var activeId = 0L
    private var recognizer: SpeechRecognizer? = null
    private val eventStream = MutableSharedFlow<SpeechEvent>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val events: Flow<SpeechEvent> = eventStream.asSharedFlow()

    suspend fun isAvailable(): Result<Boolean, String> = withContext(dispatchers.mainImmediate) {
        captureResult("Could not check offline dictation availability.") {
            SpeechRecognizer.isOnDeviceRecognitionAvailable(applicationContext)
        }
    }

    suspend fun start(): Result<Unit, String> = withContext(dispatchers.mainImmediate) {
        cancelOnMain().handleFailure { }
        val requestId = ++activeId
        val result = captureResult("Could not start offline dictation.") {
            val current = SpeechRecognizer.createOnDeviceSpeechRecognizer(applicationContext)
            recognizer = current
            current.setRecognitionListener(listenerFor(requestId))
            current.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
                putExtra(RecognizerIntent.EXTRA_ENABLE_FORMATTING, RecognizerIntent.FORMATTING_OPTIMIZE_QUALITY)
            })
        }
        if (result is Result.Failure) {
            if (activeId == requestId) activeId++
            destroyRecognizer()
        }
        result
    }

    suspend fun stop(): Result<Unit, String> = withContext(dispatchers.mainImmediate) {
        val current = recognizer ?: return@withContext Result.Success(Unit)
        val result = captureResult("Could not finish dictation.") { current.stopListening() }
        if (result is Result.Failure) {
            activeId++
            destroyRecognizer()
        }
        result
    }

    suspend fun cancel(): Result<Unit, String> = withContext(dispatchers.mainImmediate) { cancelOnMain() }

    private fun cancelOnMain(): Result<Unit, String> {
        activeId++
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

    private fun listenerFor(requestId: Long): RecognitionListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onPartialResults(partialResults: Bundle?) {}
        override fun onEvent(eventType: Int, params: Bundle?) {}

        override fun onEndOfSpeech() {
            if (activeId == requestId) eventStream.tryEmit(SpeechEvent.EndOfSpeech)
        }

        override fun onError(error: Int) {
            if (activeId != requestId) return
            activeId++
            destroyRecognizer()
            eventStream.tryEmit(SpeechEvent.Error(speechErrorMessage(error)))
        }

        override fun onResults(results: Bundle?) {
            if (activeId != requestId) return
            activeId++
            val cleanupError = (destroyRecognizer() as? Result.Failure)?.error
            val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }
            if (text == null) eventStream.tryEmit(SpeechEvent.Error("No speech was recognized. Try again."))
            else eventStream.tryEmit(SpeechEvent.Transcript(text, cleanupError))
        }
    }

    private fun speechErrorMessage(error: Int): String = when (error) {
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Allow microphone access to use dictation."
        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED -> "Offline dictation does not support this language."
        SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "Download the offline speech language in Android settings."
        SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No speech was recognized. Try again."
        SpeechRecognizer.ERROR_AUDIO -> "Could not record from the microphone."
        else -> "Offline dictation failed. Try again."
    }
}
