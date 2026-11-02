package com.zoffl.mybot.ui.chat

import com.zoffl.mybot.gateway.speech.DictationRecognizer
import io.mockk.mockk
import io.mockk.every

import com.zoffl.mybot.util.Result

import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.SpeechRecognizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.runner.RunWith
import android.app.Application
import org.robolectric.annotation.Config
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.LooperMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Before
import org.junit.After
import org.junit.Test

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
@OptIn(ExperimentalCoroutinesApi::class)
class DictationSessionTest {
    private val dispatcher = StandardTestDispatcher()
    private val observers = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    @Before fun observeSession() {
        Dispatchers.setMain(dispatcher)
        observers.launch { session.events.collect { if (it is DictationEvent.Transcript) transcripts += it.text } }
        observers.launch {
            var previous = session.state.value
            session.state.collect { current ->
                if (previous.busy != current.busy) busy += current.busy
                if (previous.error != current.error && current.error != null) errors += current.error
                previous = current
            }
        }
    }
    @After fun clearObserversAndDispatcher() { session.cancel(); observers.cancel(); Dispatchers.resetMain() }

    private val recognizers = mutableListOf<RecognizerScenario>()
    private val transcripts = mutableListOf<String>()
    private val busy = mutableListOf<Boolean>()
    private val errors = mutableListOf<String>()
    private var available = true
    private var availabilityFailure: RuntimeException? = null
    private var recognizerFactory: () -> RecognizerScenario = { RecognizerScenario() }
    private val session = DictationSession(mockk<() -> Boolean> { every { this@mockk.invoke() } answers { availabilityFailure?.let { throw it }; available } }, mockk<() -> DictationRecognizer> { every { this@mockk.hint(DictationRecognizer::class).invoke() } answers { recognizerFactory().also(recognizers::add).mock } }).apply { setResumed(true) }

    @Test
    fun speechProgressReturnsToIdleAfterResults() {
        val request = requireNotNull(session.toggle(false))
        assertEquals(DictationPhase.AwaitingPermission, session.state.value.phase)
        session.permissionResult(request, true)
        assertEquals(DictationPhase.Listening, session.state.value.phase)
        recognizers.single().listener.onEndOfSpeech()
        assertEquals(DictationPhase.Finishing, session.state.value.phase)
        recognizers.single().listener.onResults(result("Spoken words"))
        assertEquals(DictationPhase.Idle, session.state.value.phase)
        assertEquals(listOf("Spoken words"), transcripts)
    }

    @Test
    fun permissionResultSurvivesObserverReplacementWhilePaused() {
        val request = requireNotNull(session.toggle(false))
        session.setResumed(false)
        session.permissionResult(request, true)
        assertEquals(DictationPhase.AwaitingPermission, session.state.value.phase)
        assertTrue(recognizers.isEmpty())
        session.setResumed(true)
        assertEquals(DictationPhase.Listening, session.state.value.phase)
        assertEquals(1, recognizers.size)
        session.cancel()
        assertTrue(recognizers.single().destroyed)
    }

    @Test
    fun transcriptBeforeAnEventCollectorIsRetained() = runTest(dispatcher) {
        val recognizer = RecognizerScenario()
        val pending = DictationSession(mockk<() -> Boolean> { every { this@mockk.invoke() } answers { true } }, mockk<() -> DictationRecognizer> { every { this@mockk.hint(DictationRecognizer::class).invoke() } answers { recognizer.mock } })
        pending.setResumed(true)
        pending.toggle(true)
        recognizer.listener.onResults(result("Retained words"))
        assertEquals(DictationEvent.Transcript("Retained words"), pending.events.first())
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
        assertEquals(DictationPhase.Finishing, session.state.value.phase)
        assertTrue(transcripts.isEmpty())
        assertEquals(listOf(true), busy)
        recognizer.listener.onResults(result("Stopped words"))
        assertEquals(listOf("Stopped words"), transcripts)
        assertEquals(DictationPhase.Idle, session.state.value.phase)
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
        first.listener.onEndOfSpeech()
        assertEquals(DictationPhase.Listening, session.state.value.phase)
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
        assertEquals(DictationPhase.Idle, session.state.value.phase)
    }

    @Test
    fun denialAndMissingOfflineSupportDoNotCreateARecognizer() {
        val request = requireNotNull(session.toggle(false))
        session.permissionResult(request, false)
        assertEquals(1, errors.size)
        assertTrue(recognizers.isEmpty())
        assertEquals(DictationPhase.Idle, session.state.value.phase)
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

    @Test
    fun availabilityFailureLeavesPermissionAndMicrophoneUntouchedAndAllowsRetry() {
        availabilityFailure = IllegalStateException("Speech service unavailable")
        assertNull(session.toggle(false))
        assertEquals(DictationPhase.Idle, session.state.value.phase)
        assertTrue(recognizers.isEmpty())
        assertTrue(busy.isEmpty())
        assertTrue(errors.single().contains("availability"))
        availabilityFailure = null
        session.toggle(true)
        recognizers.single().listener.onResults(result("Recovered"))
        assertEquals(listOf("Recovered"), transcripts)
    }

    @Test
    fun recognizerCreationFailureReleasesBusyStateAndAllowsRetry() {
        recognizerFactory = { throw IllegalStateException("Recognizer creation failed") }
        session.toggle(true)
        assertEquals(DictationPhase.Idle, session.state.value.phase)
        assertEquals(listOf(true, false), busy)
        assertTrue(errors.single().contains("start"))
        assertTrue(recognizers.isEmpty())
        recognizerFactory = { RecognizerScenario() }
        session.toggle(true)
        recognizers.single().listener.onResults(result("Retried"))
        assertEquals(listOf("Retried"), transcripts)
    }

    @Test
    fun startFailuresDestroyTheRecognizerAndIgnoreLateCallbacks() {
        for (throws in listOf(false, true)) {
            recognizerFactory = { RecognizerScenario().apply {
                if (throws) startFailure = IllegalStateException("Speech service failed")
                else startResult = Result.Failure("Speech service refused recording")
            } }
            session.toggle(true)
            val failed = recognizers.last()
            assertEquals(DictationPhase.Idle, session.state.value.phase)
            assertTrue(failed.destroyed)
            val reportedErrors = errors.toList()
            failed.listener.onResults(result("Discarded"))
            failed.listener.onError(SpeechRecognizer.ERROR_AUDIO)
            assertTrue(transcripts.isEmpty())
            assertEquals(reportedErrors, errors)
        }
        assertEquals(2, errors.size)
        assertEquals(listOf(true, false, true, false), busy)
        recognizerFactory = { RecognizerScenario() }
        session.toggle(true)
        recognizers.last().listener.onResults(result("Recovered"))
        assertEquals(listOf("Recovered"), transcripts)
    }

    @Test
    fun stopFailuresReleaseTheMicrophoneAndAllowAnotherRecording() {
        for (throws in listOf(false, true)) {
            session.toggle(true)
            val failed = recognizers.last()
            if (throws) failed.stopFailure = IllegalStateException("Speech service stopped")
            else failed.stopResult = Result.Failure("Speech service could not stop")
            session.toggle(true)
            assertEquals(DictationPhase.Idle, session.state.value.phase)
            assertTrue(failed.destroyed)
            val reportedErrors = errors.toList()
            failed.listener.onResults(result("Too late"))
            assertTrue(transcripts.isEmpty())
            assertEquals(reportedErrors, errors)
        }
        assertEquals(2, errors.size)
        assertEquals(listOf(true, false, true, false), busy)
        session.toggle(true)
        recognizers.last().listener.onResults(result("A new recording"))
        assertEquals(listOf("A new recording"), transcripts)
    }

    @Test
    fun cleanupFailuresAreReportedWithoutKeepingRecordingActive() {
        session.toggle(true)
        val failed = recognizers.single().apply {
            cancelResult = Result.Failure("Could not cancel microphone input")
            destroyResult = Result.Failure("Could not release the recognizer")
        }
        session.cancel()
        assertEquals(DictationPhase.Idle, session.state.value.phase)
        assertEquals(listOf(true, false), busy)
        assertTrue(failed.cancelled)
        assertTrue(failed.destroyed)
        assertEquals(listOf("Could not cancel microphone input", "Could not release the recognizer"), errors)
        failed.listener.onResults(result("Cancelled recording"))
        assertTrue(transcripts.isEmpty())
        session.toggle(true)
        recognizers.last().listener.onResults(result("Current recording"))
        assertEquals(listOf("Current recording"), transcripts)
    }

    @Test
    fun aCleanupFailureDoesNotDiscardTheFinalTranscript() {
        session.toggle(true)
        val failed = recognizers.single().apply { destroyResult = Result.Failure("Recognizer cleanup failed") }
        failed.listener.onResults(result("Keep these words"))
        assertEquals(listOf("Keep these words"), transcripts)
        assertEquals(listOf("Recognizer cleanup failed"), errors)
        assertEquals(DictationPhase.Idle, session.state.value.phase)
        assertEquals(listOf(true, false), busy)
    }

    @Test
    fun anOldPermissionResponseCannotApproveOrRejectANewerRequest() {
        val oldRequest = requireNotNull(session.toggle(false))
        session.cancel()
        val currentRequest = requireNotNull(session.toggle(false))
        assertNull(session.toggle(false))
        session.permissionResult(oldRequest, true)
        session.permissionResult(oldRequest, false)
        assertEquals(DictationPhase.AwaitingPermission, session.state.value.phase)
        assertTrue(recognizers.isEmpty())
        assertTrue(errors.isEmpty())
        session.permissionResult(currentRequest, true)
        assertEquals(DictationPhase.Listening, session.state.value.phase)
        recognizers.single().listener.onResults(result("Approved current request"))
        assertEquals(listOf("Approved current request"), transcripts)
    }

    @Test
    fun recognizerErrorsReleaseTheMicrophoneAndReportWhatTheUserCanFix() {
        val cases = listOf(
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS to "microphone access",
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED to "does not support",
            SpeechRecognizer.ERROR_NO_MATCH to "No speech",
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT to "No speech",
            SpeechRecognizer.ERROR_AUDIO to "microphone",
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY to "failed",
        )
        for ((code, message) in cases) {
            session.toggle(true)
            val recognizer = recognizers.last()
            recognizer.listener.onError(code)
            assertEquals(DictationPhase.Idle, session.state.value.phase)
            assertTrue(recognizer.destroyed)
            assertFalse(recognizer.cancelled)
            assertTrue(errors.last().contains(message))
            recognizer.listener.onResults(result("Discarded after an error"))
        }
        assertEquals(cases.size, errors.size)
        assertTrue(transcripts.isEmpty())
        assertFalse(busy.last())
    }

    @Test
    fun emptyRecognitionResultsReportNoSpeechAndFinishRecording() {
        val cases = listOf(null, Bundle(), Bundle().apply {
            putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf())
        }, result("   "))
        for (results in cases) {
            session.toggle(true)
            val recognizer = recognizers.last()
            recognizer.listener.onResults(results)
            assertEquals(DictationPhase.Idle, session.state.value.phase)
            assertTrue(recognizer.destroyed)
            assertTrue(errors.last().contains("No speech"))
        }
        assertEquals(cases.size, errors.size)
        assertTrue(transcripts.isEmpty())
        assertFalse(busy.last())
    }

    @Test
    fun cancellingAfterSpeechEndsDiscardsThePendingFinalResult() {
        session.toggle(true)
        val recognizer = recognizers.single()
        recognizer.listener.onEndOfSpeech()
        session.cancel()
        recognizer.listener.onEndOfSpeech()
        recognizer.listener.onResults(result("Discarded finishing recording"))
        assertEquals(DictationPhase.Idle, session.state.value.phase)
        assertTrue(recognizer.cancelled)
        assertTrue(recognizer.destroyed)
        assertEquals(listOf(true, false), busy)
        assertTrue(transcripts.isEmpty())
        assertTrue(errors.isEmpty())
    }

    @Test
    fun disabledOrPausedDictationDoesNotRequestPermissionOrRecord() {
        session.setEnabled(false)
        assertNull(session.toggle(false))
        assertNull(session.toggle(true))
        session.setEnabled(true)
        session.setResumed(false)
        assertNull(session.toggle(false))
        assertNull(session.toggle(true))
        assertTrue(recognizers.isEmpty())
        assertTrue(busy.isEmpty())
        assertTrue(errors.isEmpty())
        session.setResumed(true)
        session.toggle(true)
        recognizers.single().listener.onResults(result("Visible recording"))
        assertEquals(listOf("Visible recording"), transcripts)
    }

    private fun result(text: String) = Bundle().apply {
        putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf(text))
    }

    private class RecognizerScenario {
        lateinit var listener: RecognitionListener
        var stops = 0
        var cancelled = false
        var destroyed = false
        var startResult: Result<Unit, String> = Result.Success(Unit)
        var stopResult: Result<Unit, String> = Result.Success(Unit)
        var cancelResult: Result<Unit, String> = Result.Success(Unit)
        var destroyResult: Result<Unit, String> = Result.Success(Unit)
        var startFailure: RuntimeException? = null
        var stopFailure: RuntimeException? = null
        val mock = mockk<DictationRecognizer> {
            every { start(any()) } answers {
                listener = firstArg()
                startFailure?.let { throw it }
                startResult
            }
            every { stop() } answers {
                stops++
                stopFailure?.let { throw it }
                stopResult
            }
            every { cancel() } answers { cancelled = true; cancelResult }
            every { destroy() } answers { destroyed = true; destroyResult }
        }
    }
}
