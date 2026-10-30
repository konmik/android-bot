package com.zoffl.mybot.ui.chat

import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.captureResult

import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.SpeechRecognizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.runner.RunWith
import android.app.Application
import org.robolectric.annotation.Config
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.LooperMode
import org.junit.Test
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class DictationSessionTest {
    private val recognizers = mutableListOf<FakeRecognizer>()
    private val transcripts = mutableListOf<String>()
    private val busy = mutableListOf<Boolean>()
    private val errors = mutableListOf<String>()
    private var available = true
    private val session = DictationSession(
        available = { available },
        createRecognizer = { FakeRecognizer().also(recognizers::add) },
        onTranscript = transcripts::add,
        onBusy = busy::add,
        onError = errors::add,
    ).apply { setResumed(true) }

    @Test
    fun viewModelExposesSpeechProgressAndReturnsToIdleAfterResults() {
        val model = DictationViewModel(RuntimeEnvironment.getApplication(), session)
        model.toggle()
        assertTrue(model.state.value.requestPermission)
        model.consumePermissionRequest()
        assertFalse(model.state.value.requestPermission)
        assertEquals(DictationPhase.AwaitingPermission, model.state.value.phase)
        model.permissionResult(true)
        assertEquals(DictationPhase.Listening, model.state.value.phase)
        recognizers.single().listener.onEndOfSpeech()
        assertEquals(DictationPhase.Finishing, model.state.value.phase)
        recognizers.single().listener.onResults(result("Spoken words"))
        assertEquals(DictationPhase.Idle, model.state.value.phase)
        assertEquals(listOf("Spoken words"), transcripts)
    }

    @Test
    fun permissionResultSurvivesObserverReplacementWhilePaused() {
        val model = DictationViewModel(RuntimeEnvironment.getApplication(), session)
        model.toggle()
        assertTrue(model.state.value.requestPermission)
        model.consumePermissionRequest()
        model.setResumed(false)
        model.permissionResult(true)
        assertEquals(DictationPhase.AwaitingPermission, model.state.value.phase)
        assertTrue(recognizers.isEmpty())
        model.setResumed(true)
        assertFalse(model.state.value.requestPermission)
        assertEquals(DictationPhase.Listening, model.state.value.phase)
        assertEquals(1, recognizers.size)
        model.cancel()
        assertTrue(recognizers.single().destroyed)
    }

    @Test
    fun finalTranscriptArrivesOnceAndPartialResultsDoNotCommit() {
        session.toggle(true)
        val recognizer = recognizers.single()
        recognizer.listener.onPartialResults(result("partial"))
        assertTrue(transcripts.isEmpty())
        recognizer.listener.onResults(result("  Final words.  "))
        recognizer.listener.onResults(result("Duplicate"))
        recognizer.listener.onError(SpeechRecognizer.ERROR_NO_MATCH)
        assertEquals(listOf("Final words."), transcripts)
        assertEquals(listOf(true, false), busy)
        assertTrue(errors.isEmpty())
        assertTrue(recognizer.destroyed)
    }

    @Test
    fun stopWaitsForFinalTranscriptAndIgnoresRepeatedTaps() {
        session.toggle(true)
        val recognizer = recognizers.single()
        session.toggle(true)
        session.toggle(true)
        assertEquals(1, recognizer.stops)
        assertTrue(session.state.value is DictationState.Finishing)
        assertTrue(transcripts.isEmpty())
        assertEquals(listOf(true), busy)
        recognizer.listener.onResults(result("Stopped words"))
        assertEquals(listOf("Stopped words"), transcripts)
        assertEquals(DictationState.Idle, session.state.value)
    }

    @Test
    fun backgroundingDiscardsLateResultsAndAllowsANewRecording() {
        session.toggle(true)
        val first = recognizers.single()
        session.setResumed(false)
        first.listener.onResults(result("Discard me"))
        assertTrue(first.cancelled)
        assertTrue(first.destroyed)
        assertTrue(transcripts.isEmpty())
        session.setResumed(true)
        session.toggle(true)
        first.listener.onResults(result("Still stale"))
        recognizers.last().listener.onResults(result("Current words"))
        assertEquals(listOf("Current words"), transcripts)
    }

    @Test
    fun permissionResultBeforeResumeStartsOnlyAfterResume() {
        val request = requireNotNull(session.toggle(false))
        session.setResumed(false)
        session.permissionResult(request, true)
        assertTrue(recognizers.isEmpty())
        assertEquals(listOf(true), busy)
        session.setResumed(true)
        assertEquals(1, recognizers.size)
        recognizers.single().listener.onResults(result("Permission granted"))
        assertEquals(listOf("Permission granted"), transcripts)
    }

    @Test
    fun cancellationInvalidatesPermissionResultAndRecordingCallbacks() {
        val request = requireNotNull(session.toggle(false))
        session.cancel()
        session.permissionResult(request, true)
        assertTrue(recognizers.isEmpty())
        session.toggle(true)
        val recognizer = recognizers.single()
        session.setEnabled(false)
        recognizer.listener.onResults(result("Wrong chat"))
        recognizer.listener.onError(SpeechRecognizer.ERROR_AUDIO)
        assertTrue(transcripts.isEmpty())
        assertTrue(errors.isEmpty())
        assertEquals(DictationState.Idle, session.state.value)
    }

    @Test
    fun denialAndMissingOfflineSupportDoNotCreateARecognizer() {
        val request = requireNotNull(session.toggle(false))
        session.permissionResult(request, false)
        assertEquals(1, errors.size)
        assertTrue(recognizers.isEmpty())
        assertEquals(DictationState.Idle, session.state.value)
        available = false
        session.toggle(true)
        assertEquals(2, errors.size)
        assertTrue(recognizers.isEmpty())
        assertTrue(transcripts.isEmpty())
    }

    @Test
    fun missingLanguageReportsErrorAndReleasesMicrophone() {
        session.toggle(true)
        val recognizer = recognizers.single()
        recognizer.listener.onError(SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE)
        assertEquals(1, errors.size)
        assertTrue(errors.single().contains("offline speech language"))
        assertTrue(recognizer.destroyed)
        assertFalse(recognizer.cancelled)
        assertTrue(transcripts.isEmpty())
        assertEquals(listOf(true, false), busy)
    }

    private fun result(text: String) = Bundle().apply {
        putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf(text))
    }

    private class FakeRecognizer : DictationRecognizer {
        lateinit var listener: RecognitionListener
        var stops = 0
        var cancelled = false
        var destroyed = false

        override fun start(listener: RecognitionListener): Result<Unit, String> = captureResult("Could not start offline dictation.") {
            this.listener = listener
        }

        override fun stop(): Result<Unit, String> { stops++; return Result.Success(Unit) }
        override fun cancel(): Result<Unit, String> { cancelled = true; return Result.Success(Unit) }
        override fun destroy(): Result<Unit, String> { destroyed = true; return Result.Success(Unit) }
    }
}
