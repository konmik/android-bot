package com.zoffl.mybot.ui.chat

import android.app.Application
import android.os.Bundle
import android.speech.SpeechRecognizer
import com.zoffl.mybot.gateway.speech.SpeechEvent
import com.zoffl.mybot.gateway.speech.SpeechGateway
import com.zoffl.mybot.gateway.speech.extractSpeechTranscript
import com.zoffl.mybot.gateway.speech.speechErrorMessage
import com.zoffl.mybot.stateful.speech.Dictation
import com.zoffl.mybot.stateful.speech.DictationPhase
import com.zoffl.mybot.util.Result
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
@OptIn(ExperimentalCoroutinesApi::class)
class DictationSessionTest {
    private val dispatcher = UnconfinedTestDispatcher()
    private val observers = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val gateway = SpeechGatewayScenario()
    private lateinit var session: Dictation
    private val transcripts = mutableListOf<String>()
    private val recognitionProgressChanges = mutableListOf<Boolean>()
    private val errors = mutableListOf<String>()

    @Before
    fun observeSession() {
        Dispatchers.setMain(dispatcher)
        session = Dictation(gateway.mock).apply { setResumed(true) }
        observers.launch {
            var previous = session.state.value
            session.state.collect { current ->
                val wasRecognizing = previous.phase != DictationPhase.Idle
                val recognizing = current.phase != DictationPhase.Idle
                if (wasRecognizing != recognizing) recognitionProgressChanges += recognizing
                if (previous.error != current.error && current.error != null) errors += current.error
                if (previous.transcript != current.transcript && current.transcript != null) transcripts += current.transcript.text
                previous = current
            }
        }
    }

    @After
    fun clearObserversAndDispatcher() {
        session.cancel()
        observers.cancel()
        Dispatchers.resetMain()
    }

    @Test
    fun speechProgressReturnsToIdleAfterResults() {
        session.toggle()
        assertEquals(DictationPhase.Listening, session.state.value.phase)
        gateway.endOfSpeech()
        assertEquals(DictationPhase.Finishing, session.state.value.phase)
        gateway.transcript("Spoken words")
        assertEquals(DictationPhase.Idle, session.state.value.phase)
        assertEquals(listOf("Spoken words"), transcripts)
    }

    @Test
    fun transcriptBeforeACollectorIsRetained() {
        val localGateway = SpeechGatewayScenario()
        val pending = Dictation(localGateway.mock).apply { setResumed(true) }
        pending.toggle()
        localGateway.transcript("Retained words")
        assertEquals("Retained words", pending.state.value.transcript?.text)
    }

    @Test
    fun cancellingBufferedDictationKeepsItOutOfTheNextRecording() {
        val localGateway = SpeechGatewayScenario()
        val pending = Dictation(localGateway.mock).apply { setResumed(true) }
        pending.toggle()
        localGateway.transcript("Cancelled words")
        pending.cancel()
        assertNull(pending.state.value.transcript)
        pending.toggle()
        assertNull(pending.state.value.transcript)
        localGateway.transcript("Current words")
        assertEquals("Current words", pending.state.value.transcript?.text)
    }

    @Test
    fun finalTranscriptArrivesOnceAndLateEventsAreIgnored() {
        session.toggle()
        val requestId = gateway.lastRequestId
        gateway.emit(SpeechEvent.Transcript(requestId, "Final words."))
        gateway.emit(SpeechEvent.Transcript(requestId, "Duplicate"))
        gateway.emit(SpeechEvent.Error(requestId, "No speech was recognized. Try again."))
        assertEquals(listOf("Final words."), transcripts)
        assertEquals(listOf(true, false), recognitionProgressChanges)
        assertTrue(errors.isEmpty())
    }

    @Test
    fun stopWaitsForFinalTranscriptAndIgnoresRepeatedTaps() {
        session.toggle()
        session.toggle()
        session.toggle()
        assertEquals(1, gateway.stops)
        assertEquals(DictationPhase.Finishing, session.state.value.phase)
        assertTrue(transcripts.isEmpty())
        assertEquals(listOf(true), recognitionProgressChanges)
        gateway.transcript("Stopped words")
        assertEquals(listOf("Stopped words"), transcripts)
        assertEquals(DictationPhase.Idle, session.state.value.phase)
    }

    @Test
    fun backgroundingDiscardsLateResultsAndAllowsANewRecording() {
        session.toggle()
        val firstRequest = gateway.lastRequestId
        session.setResumed(false)
        gateway.emit(SpeechEvent.Transcript(firstRequest, "Discard me"))
        assertEquals(1, gateway.cancels)
        assertTrue(transcripts.isEmpty())
        session.setResumed(true)
        session.toggle()
        gateway.emit(SpeechEvent.EndOfSpeech(firstRequest))
        assertEquals(DictationPhase.Listening, session.state.value.phase)
        gateway.emit(SpeechEvent.Transcript(firstRequest, "Still stale"))
        gateway.transcript("Current words")
        assertEquals(listOf("Current words"), transcripts)
    }

    @Test
    fun cancellationInvalidatesRecordingCallbacks() {
        session.toggle()
        val requestId = gateway.lastRequestId
        session.setEnabled(false)
        gateway.emit(SpeechEvent.Transcript(requestId, "Wrong chat"))
        gateway.emit(SpeechEvent.Error(requestId, "Could not record from the microphone."))
        assertTrue(transcripts.isEmpty())
        assertTrue(errors.isEmpty())
        assertEquals(DictationPhase.Idle, session.state.value.phase)
    }

    @Test
    fun denialAndMissingOfflineSupportDoNotStartGateway() {
        gateway.permissionGranted = false
        session.toggle()
        assertEquals(1, errors.size)
        assertEquals(0, gateway.starts)
        assertEquals(DictationPhase.Idle, session.state.value.phase)
        gateway.permissionGranted = true
        gateway.availableResult = Result.Success(false)
        session.toggle()
        assertEquals(2, errors.size)
        assertEquals(0, gateway.starts)
        assertTrue(transcripts.isEmpty())
    }

    @Test
    fun availabilityFailureLeavesPermissionAndMicrophoneUntouchedAndAllowsRetry() {
        gateway.permissionGranted = false
        gateway.availableResult = Result.Failure("Could not check offline dictation availability.")
        session.toggle()
        assertEquals(DictationPhase.Idle, session.state.value.phase)
        assertEquals(0, gateway.starts)
        assertTrue(recognitionProgressChanges.isEmpty())
        assertTrue(errors.single().contains("availability"))
        gateway.availableResult = Result.Success(true)
        gateway.permissionGranted = true
        session.toggle()
        gateway.transcript("Recovered")
        assertEquals(listOf("Recovered"), transcripts)
    }

    @Test
    fun startFailuresLeaveDictationIdleAndIgnoreLateEvents() {
        gateway.startResult = Result.Failure("Speech service refused recording")
        session.toggle()
        val failedRequest = gateway.lastRequestId
        assertEquals(DictationPhase.Idle, session.state.value.phase)
        val reportedErrors = errors.toList()
        gateway.emit(SpeechEvent.Transcript(failedRequest, "Discarded"))
        gateway.emit(SpeechEvent.Error(failedRequest, "Late error"))
        assertTrue(transcripts.isEmpty())
        assertEquals(reportedErrors, errors)
        assertEquals(listOf(true, false), recognitionProgressChanges)
        gateway.startResult = Result.Success(Unit)
        session.toggle()
        gateway.transcript("Recovered")
        assertEquals(listOf("Recovered"), transcripts)
    }

    @Test
    fun stopFailuresReleaseDictationAndAllowAnotherRecording() {
        session.toggle()
        val failedRequest = gateway.lastRequestId
        gateway.stopResult = Result.Failure("Speech service could not stop")
        session.toggle()
        assertEquals(DictationPhase.Idle, session.state.value.phase)
        val reportedErrors = errors.toList()
        gateway.emit(SpeechEvent.Transcript(failedRequest, "Too late"))
        assertTrue(transcripts.isEmpty())
        assertEquals(reportedErrors, errors)
        gateway.stopResult = Result.Success(Unit)
        session.toggle()
        gateway.transcript("A new recording")
        assertEquals(listOf("A new recording"), transcripts)
    }

    @Test
    fun cleanupFailuresAreReportedWithoutKeepingRecordingActive() {
        session.toggle()
        val requestId = gateway.lastRequestId
        gateway.cancelResult = Result.Failure("Could not cancel microphone input")
        session.cancel()
        assertEquals(DictationPhase.Idle, session.state.value.phase)
        assertEquals(listOf(true, false), recognitionProgressChanges)
        assertEquals(1, gateway.cancels)
        assertEquals(listOf("Could not cancel microphone input"), errors)
        gateway.emit(SpeechEvent.Transcript(requestId, "Cancelled recording"))
        assertTrue(transcripts.isEmpty())
        gateway.cancelResult = Result.Success(Unit)
        session.toggle()
        gateway.transcript("Current recording")
        assertEquals(listOf("Current recording"), transcripts)
    }

    @Test
    fun aCleanupFailureDoesNotDiscardTheFinalTranscript() {
        session.toggle()
        gateway.emit(SpeechEvent.Transcript(gateway.lastRequestId, "Keep these words", error = "Recognizer cleanup failed"))
        assertEquals(listOf("Keep these words"), transcripts)
        assertEquals(listOf("Recognizer cleanup failed"), errors)
        assertEquals(DictationPhase.Idle, session.state.value.phase)
        assertEquals(listOf(true, false), recognitionProgressChanges)
    }

    @Test
    fun speechErrorMappingReportsWhatTheUserCanFix() {
        val cases = listOf(
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS to "microphone access",
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED to "does not support",
            SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE to "offline speech language",
            SpeechRecognizer.ERROR_NO_MATCH to "No speech",
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT to "No speech",
            SpeechRecognizer.ERROR_AUDIO to "microphone",
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY to "failed",
        )
        for ((code, expected) in cases) {
            assertTrue(speechErrorMessage(code).contains(expected))
        }
    }

    @Test
    fun emptyRecognitionResultsExtractAsNullAndNonEmptyResultsTrim() {
        val empty = listOf(null, Bundle(), Bundle().apply {
            putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf())
        }, Bundle().apply {
            putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf("   "))
        })
        for (bundle in empty) {
            assertNull(extractSpeechTranscript(bundle))
        }
        val filled = Bundle().apply {
            putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf("  Final words.  "))
        }
        assertEquals("Final words.", extractSpeechTranscript(filled))
    }

    @Test
    fun cancellingAfterSpeechEndsDiscardsThePendingFinalResult() {
        session.toggle()
        val requestId = gateway.lastRequestId
        gateway.endOfSpeech()
        session.cancel()
        gateway.emit(SpeechEvent.EndOfSpeech(requestId))
        gateway.emit(SpeechEvent.Transcript(requestId, "Discarded finishing recording"))
        assertEquals(DictationPhase.Idle, session.state.value.phase)
        assertEquals(1, gateway.cancels)
        assertEquals(listOf(true, false), recognitionProgressChanges)
        assertTrue(transcripts.isEmpty())
        assertTrue(errors.isEmpty())
    }

    @Test
    fun disabledOrPausedDictationDoesNotStartRecording() {
        session.setEnabled(false)
        gateway.permissionGranted = false
        session.toggle()
        gateway.permissionGranted = true
        session.toggle()
        session.setEnabled(true)
        session.setResumed(false)
        gateway.permissionGranted = false
        session.toggle()
        gateway.permissionGranted = true
        session.toggle()
        assertEquals(0, gateway.starts)
        assertTrue(recognitionProgressChanges.isEmpty())
        assertTrue(errors.isEmpty())
        session.setResumed(true)
        session.toggle()
        gateway.transcript("Visible recording")
        assertEquals(listOf("Visible recording"), transcripts)
    }

    private class SpeechGatewayScenario {
        private val stream = MutableSharedFlow<SpeechEvent>(extraBufferCapacity = 64)
        var lastRequestId = ""
        var starts = 0
        var stops = 0
        var cancels = 0
        var availableResult: Result<Boolean, String> = Result.Success(true)
        var permissionGranted = true
        var startResult: Result<Unit, String> = Result.Success(Unit)
        var stopResult: Result<Unit, String> = Result.Success(Unit)
        var cancelResult: Result<Unit, String> = Result.Success(Unit)

        val mock = mockk<SpeechGateway> {
            every { events } returns stream
            every { isAvailable() } answers { availableResult }
            every { hasMicrophonePermission() } answers { permissionGranted }
            every { start(any()) } answers {
                lastRequestId = firstArg()
                starts++
                startResult
            }
            every { stop(any()) } answers {
                stops++
                stopResult
            }
            every { cancel() } answers {
                cancels++
                cancelResult
            }
        }

        fun emit(event: SpeechEvent) {
            check(stream.tryEmit(event))
        }

        fun endOfSpeech() = emit(SpeechEvent.EndOfSpeech(lastRequestId))
        fun transcript(text: String) = emit(SpeechEvent.Transcript(lastRequestId, text))
    }
}
