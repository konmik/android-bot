package com.zoffl.android.bot.ui.chat

import com.zoffl.android.bot.util.AppDispatchers
import android.app.Application
import com.zoffl.android.bot.fixtures.mockPermissions
import com.zoffl.android.bot.gateway.permissions.AppPermission
import com.zoffl.android.bot.gateway.permissions.AppPermissionState
import com.zoffl.android.bot.gateway.speech.SpeechEvent
import com.zoffl.android.bot.gateway.speech.SpeechGateway
import com.zoffl.android.bot.stateful.speech.Dictation
import com.zoffl.android.bot.stateful.speech.DictationState
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.resolve
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlin.test.assertIs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import com.zoffl.android.bot.stateful.speech.error

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
@OptIn(ExperimentalCoroutinesApi::class)
class DictationSessionTest {
    private val dispatcher = UnconfinedTestDispatcher()
    private val observers = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val gateway = SpeechGatewayScenario()
    private val permissionState = MutableStateFlow(AppPermissionState(emptyList()))
    private val permissions = mockPermissions(permissionState)
    private lateinit var session: Dictation
    private val transcripts = mutableListOf<String>()
    private val recognitionProgressChanges = mutableListOf<Boolean>()
    private val errors = mutableListOf<String>()

    @Before
    fun observeSession() {
        Dispatchers.setMain(dispatcher)
        session = Dictation(gateway.mock, permissions, AppDispatchers())
        observers.launch {
            var previous = session.state.value
            session.state.collect { current ->
                val wasRecognizing = previous !is DictationState.Idle
                val recognizing = current !is DictationState.Idle
                if (wasRecognizing != recognizing) recognitionProgressChanges += recognizing
                if (previous.error != current.error && current.error != null) {
                    errors += current.error!!.resolve(RuntimeEnvironment.getApplication())
                }
                val prevTranscript = (previous as? DictationState.Idle)?.transcript
                val currTranscript = (current as? DictationState.Idle)?.transcript
                if (prevTranscript != currTranscript && currTranscript != null) transcripts += currTranscript.text
                previous = current
            }
        }
    }

    @After
    fun clearObserversAndDispatcher() {
        runBlocking { session.cancel() }
        observers.cancel()
        Dispatchers.resetMain()
    }

    @Test
    fun speechProgressReturnsToIdleAfterResults() = runTest {
        session.toggle()
        assertIs<DictationState.Listening>(session.state.value)
        gateway.endOfSpeech()
        assertIs<DictationState.Finishing>(session.state.value)
        gateway.transcript("Spoken words")
        assertIs<DictationState.Idle>(session.state.value)
        assertEquals(listOf("Spoken words"), transcripts)
    }

    @Test
    fun transcriptBeforeACollectorIsRetained() = runTest {
        val localGateway = SpeechGatewayScenario()
        val pending = Dictation(localGateway.mock, permissions, AppDispatchers())
        pending.toggle()
        localGateway.transcript("Retained words")
        assertEquals("Retained words", assertIs<DictationState.Idle>(pending.state.value).transcript?.text)
    }

    @Test
    fun cancellingBufferedDictationKeepsItOutOfTheNextRecording() = runTest {
        val localGateway = SpeechGatewayScenario()
        val pending = Dictation(localGateway.mock, permissions, AppDispatchers())
        pending.toggle()
        localGateway.transcript("Cancelled words")
        pending.cancel()
        assertNull(assertIs<DictationState.Idle>(pending.state.value).transcript)
        pending.toggle()
        assertIs<DictationState.Listening>(pending.state.value)
        localGateway.transcript("Current words")
        assertEquals("Current words", assertIs<DictationState.Idle>(pending.state.value).transcript?.text)
    }

    @Test
    fun finalTranscriptArrivesOnceAndLateEventsAreIgnored() = runTest {
        session.toggle()
        gateway.emit(SpeechEvent.Transcript("Final words."))
        gateway.emit(SpeechEvent.Transcript("Duplicate"))
        gateway.emit(SpeechEvent.Error("No speech was recognized. Try again."))
        assertEquals(listOf("Final words."), transcripts)
        assertEquals(listOf(true, false), recognitionProgressChanges)
        assertTrue(errors.isEmpty())
    }

    @Test
    fun stopWaitsForFinalTranscriptAndIgnoresRepeatedTaps() = runTest {
        session.toggle()
        session.toggle()
        session.toggle()
        assertEquals(1, gateway.stops)
        assertIs<DictationState.Finishing>(session.state.value)
        assertTrue(transcripts.isEmpty())
        assertEquals(listOf(true), recognitionProgressChanges)
        gateway.transcript("Stopped words")
        assertEquals(listOf("Stopped words"), transcripts)
        assertIs<DictationState.Idle>(session.state.value)
    }

    @Test
    fun cancellingDiscardsLateResultsAndAllowsANewRecording() = runTest {
        session.toggle()
        session.cancel()
        gateway.emit(SpeechEvent.Transcript("Discard me"))
        assertEquals(1, gateway.cancels)
        assertTrue(transcripts.isEmpty())
        session.toggle()
        assertIs<DictationState.Listening>(session.state.value)
        gateway.transcript("Current words")
        assertEquals(listOf("Current words"), transcripts)
    }

    @Test
    fun cancellationInvalidatesRecordingCallbacks() = runTest {
        session.toggle()
        session.cancel()
        gateway.emit(SpeechEvent.Transcript("Wrong chat"))
        gateway.emit(SpeechEvent.Error("Could not record from the microphone."))
        assertTrue(transcripts.isEmpty())
        assertTrue(errors.isEmpty())
        assertIs<DictationState.Idle>(session.state.value)
    }

    @Test
    fun denialAndMissingOfflineSupportDoNotStartGateway() = runTest {
        permissionState.value = AppPermissionState(listOf(AppPermission.Microphone))
        session.toggle()
        assertEquals(1, errors.size)
        assertEquals(0, gateway.starts)
        assertIs<DictationState.Idle>(session.state.value)
        permissionState.value = AppPermissionState(emptyList())
        gateway.availableResult = Result.Success(false)
        session.toggle()
        assertEquals(2, errors.size)
        assertEquals(0, gateway.starts)
        assertTrue(transcripts.isEmpty())
    }

    @Test
    fun availabilityFailureLeavesPermissionAndMicrophoneUntouchedAndAllowsRetry() = runTest {
        permissionState.value = AppPermissionState(listOf(AppPermission.Microphone))
        gateway.availableResult = Result.Failure("Could not check offline dictation availability.")
        session.toggle()
        assertIs<DictationState.Idle>(session.state.value)
        assertEquals(0, gateway.starts)
        assertTrue(recognitionProgressChanges.isEmpty())
        assertTrue(errors.single().contains("availability"))
        gateway.availableResult = Result.Success(true)
        permissionState.value = AppPermissionState(emptyList())
        session.toggle()
        gateway.transcript("Recovered")
        assertEquals(listOf("Recovered"), transcripts)
    }

    @Test
    fun startFailuresLeaveDictationIdleAndIgnoreLateEvents() = runTest {
        gateway.startResult = Result.Failure("Speech service refused recording")
        session.toggle()
        assertIs<DictationState.Idle>(session.state.value)
        val reportedErrors = errors.toList()
        gateway.emit(SpeechEvent.Transcript("Discarded"))
        gateway.emit(SpeechEvent.Error("Late error"))
        assertTrue(transcripts.isEmpty())
        assertEquals(reportedErrors, errors)
        assertEquals(listOf(true, false), recognitionProgressChanges)
        gateway.startResult = Result.Success(Unit)
        session.toggle()
        gateway.transcript("Recovered")
        assertEquals(listOf("Recovered"), transcripts)
    }

    @Test
    fun stopFailuresReleaseDictationAndAllowAnotherRecording() = runTest {
        session.toggle()
        gateway.stopResult = Result.Failure("Speech service could not stop")
        session.toggle()
        assertIs<DictationState.Idle>(session.state.value)
        val reportedErrors = errors.toList()
        gateway.emit(SpeechEvent.Transcript("Too late"))
        assertTrue(transcripts.isEmpty())
        assertEquals(reportedErrors, errors)
        gateway.stopResult = Result.Success(Unit)
        session.toggle()
        gateway.transcript("A new recording")
        assertEquals(listOf("A new recording"), transcripts)
    }

    @Test
    fun cleanupFailuresAreReportedWithoutKeepingRecordingActive() = runTest {
        session.toggle()
        gateway.cancelResult = Result.Failure("Could not cancel microphone input")
        session.cancel()
        assertIs<DictationState.Idle>(session.state.value)
        assertEquals(listOf(true, false), recognitionProgressChanges)
        assertEquals(1, gateway.cancels)
        assertEquals(listOf("Could not cancel microphone input"), errors)
        gateway.emit(SpeechEvent.Transcript("Cancelled recording"))
        assertTrue(transcripts.isEmpty())
        gateway.cancelResult = Result.Success(Unit)
        session.toggle()
        gateway.transcript("Current recording")
        assertEquals(listOf("Current recording"), transcripts)
    }

    @Test
    fun aCleanupFailureDoesNotDiscardTheFinalTranscript() = runTest {
        session.toggle()
        gateway.emit(SpeechEvent.Transcript("Keep these words", error = "Recognizer cleanup failed"))
        assertEquals(listOf("Keep these words"), transcripts)
        assertEquals(listOf("Recognizer cleanup failed"), errors)
        assertIs<DictationState.Idle>(session.state.value)
        assertEquals(listOf(true, false), recognitionProgressChanges)
    }

    @Test
    fun cancellingAfterSpeechEndsDiscardsThePendingFinalResult() = runTest {
        session.toggle()
        gateway.endOfSpeech()
        session.cancel()
        gateway.emit(SpeechEvent.EndOfSpeech)
        gateway.emit(SpeechEvent.Transcript("Discarded finishing recording"))
        assertIs<DictationState.Idle>(session.state.value)
        assertEquals(1, gateway.cancels)
        assertEquals(listOf(true, false), recognitionProgressChanges)
        assertTrue(transcripts.isEmpty())
        assertTrue(errors.isEmpty())
    }

    private class SpeechGatewayScenario {
        private val stream = MutableSharedFlow<SpeechEvent>(extraBufferCapacity = 64)
        var starts = 0
        var stops = 0
        var cancels = 0
        var availableResult: Result<Boolean, String> = Result.Success(true)
        var startResult: Result<Unit, String> = Result.Success(Unit)
        var stopResult: Result<Unit, String> = Result.Success(Unit)
        var cancelResult: Result<Unit, String> = Result.Success(Unit)

        val mock = mockk<SpeechGateway> {
            every { events } returns stream
            coEvery { isAvailable() } coAnswers { availableResult }
            coEvery { start() } coAnswers {
                starts++
                startResult
            }
            coEvery { stop() } coAnswers {
                stops++
                stopResult
            }
            coEvery { cancel() } coAnswers {
                cancels++
                cancelResult
            }
        }

        fun emit(event: SpeechEvent) {
            check(stream.tryEmit(event))
        }

        fun endOfSpeech() = emit(SpeechEvent.EndOfSpeech)
        fun transcript(text: String) = emit(SpeechEvent.Transcript(text))
    }
}
