package com.zoffl.mybot.gateway.speech

import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.captureResult
import android.content.Context
import android.content.Intent
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import java.util.Locale

interface DictationRecognizer {
    fun start(listener: RecognitionListener): Result<Unit, String>
    fun stop(): Result<Unit, String>
    fun cancel(): Result<Unit, String>
    fun destroy(): Result<Unit, String>
}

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
