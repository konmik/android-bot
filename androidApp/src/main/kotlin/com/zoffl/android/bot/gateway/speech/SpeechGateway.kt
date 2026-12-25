package com.zoffl.android.bot.gateway.speech

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import com.zoffl.android.bot.R
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.handleFailure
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
    private val speechErrorMessages = mapOf(
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS to R.string.dictation_error_allow_microphone,
        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED to R.string.dictation_error_language_unsupported,
        SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE to R.string.dictation_error_download_language,
        SpeechRecognizer.ERROR_NO_MATCH to R.string.dictation_error_no_speech,
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT to R.string.dictation_error_no_speech,
        SpeechRecognizer.ERROR_AUDIO to R.string.dictation_error_record_audio,
    )
    private val applicationContext = context.applicationContext
    private var activeId = 0L
    private var recognizer: SpeechRecognizer? = null
    private val eventStream = MutableSharedFlow<SpeechEvent>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val events: Flow<SpeechEvent> = eventStream.asSharedFlow()

    suspend fun isAvailable(): Result<Boolean, String> = withContext(dispatchers.mainImmediate) {
        captureResult({ applicationContext.getString(R.string.dictation_error_check_availability) }) {
            SpeechRecognizer.isOnDeviceRecognitionAvailable(applicationContext)
        }
    }

    suspend fun start(): Result<Unit, String> = withContext(dispatchers.mainImmediate) {
        startOnMain()
    }

    private fun startOnMain(): Result<Unit, String> {
        cancelOnMain().handleFailure { }
        val requestId = ++activeId
        val result = captureResult({ applicationContext.getString(R.string.dictation_error_start) }) {
            beginListening(requestId)
        }
        cleanupFailedStart(result, requestId)
        return result
    }

    private fun beginListening(requestId: Long) {
        val current = SpeechRecognizer.createOnDeviceSpeechRecognizer(applicationContext)
        recognizer = current
        current.setRecognitionListener(listenerFor(requestId))
        current.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
            putExtra(RecognizerIntent.EXTRA_ENABLE_FORMATTING, RecognizerIntent.FORMATTING_OPTIMIZE_QUALITY)
        })
    }

    private fun cleanupFailedStart(result: Result<Unit, String>, requestId: Long) {
        if (result !is Result.Failure) return
        advanceActiveIdIfCurrent(requestId)
        destroyRecognizer()
    }

    private fun advanceActiveIdIfCurrent(requestId: Long) {
        if (activeId == requestId) activeId++
    }

    suspend fun stop(): Result<Unit, String> = withContext(dispatchers.mainImmediate) {
        stopOnMain()
    }

    private fun stopOnMain(): Result<Unit, String> {
        val current = recognizer ?: return Result.Success(Unit)
        return stopRecognizer(current)
    }

    private fun stopRecognizer(current: SpeechRecognizer): Result<Unit, String> {
        val result = captureResult({ applicationContext.getString(R.string.dictation_error_finish) }) { current.stopListening() }
        if (result is Result.Failure) {
            activeId++
            destroyRecognizer()
        }
        return result
    }

    suspend fun cancel(): Result<Unit, String> = withContext(dispatchers.mainImmediate) { cancelOnMain() }

    private fun cancelOnMain(): Result<Unit, String> {
        activeId++
        val current = recognizer ?: return Result.Success(Unit)
        return cancelAndDestroy(current)
    }

    private fun cancelAndDestroy(current: SpeechRecognizer): Result<Unit, String> {
        recognizer = null
        val cancelled = captureResult({ applicationContext.getString(R.string.dictation_error_cancel) }) { current.cancel() }
        val destroyed = captureResult({ applicationContext.getString(R.string.dictation_error_finish) }) { current.destroy() }
        return firstFailure(cancelled, destroyed)
    }

    private fun firstFailure(first: Result<Unit, String>, second: Result<Unit, String>): Result<Unit, String> =
        if (first is Result.Failure) first else second

    private fun destroyRecognizer(): Result<Unit, String> {
        val current = recognizer ?: return Result.Success(Unit)
        recognizer = null
        return captureResult({ applicationContext.getString(R.string.dictation_error_finish) }) { current.destroy() }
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
            handleRecognitionResults(requestId, results)
        }
    }

    private fun handleRecognitionResults(requestId: Long, results: Bundle?) {
        if (activeId != requestId) return
        activeId++
        val cleanupError = failureMessage(destroyRecognizer())
        val text = extractTranscript(results)
        emitTranscriptOrEmpty(text, cleanupError)
    }

    private fun failureMessage(result: Result<Unit, String>): String? =
        if (result is Result.Failure) result.error else null

    private fun extractTranscript(results: Bundle?): String? {
        if (results == null) return null
        return extractTranscriptFromBundle(results)
    }

    private fun extractTranscriptFromBundle(results: Bundle): String? {
        val list = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) ?: return null
        return firstNonEmptyTrimmed(list)
    }

    private fun firstNonEmptyTrimmed(list: List<String>): String? {
        val first = list.firstOrNull() ?: return null
        return nonEmptyTrimmed(first)
    }

    private fun nonEmptyTrimmed(text: String): String? {
        val trimmed = text.trim()
        return if (trimmed.isNotEmpty()) trimmed else null
    }

    private fun emitTranscriptOrEmpty(text: String?, cleanupError: String?) {
        if (text == null) eventStream.tryEmit(SpeechEvent.Error(applicationContext.getString(R.string.dictation_error_no_speech)))
        else eventStream.tryEmit(SpeechEvent.Transcript(text, cleanupError))
    }

    private fun speechErrorMessage(error: Int): String =
        applicationContext.getString(speechErrorMessages[error] ?: R.string.dictation_error_failed)
}
