package com.zoffl.android.bot

import android.app.Application
import android.content.Context
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.SpeechRecognizer
import com.zoffl.android.bot.gateway.speech.SpeechEvent
import com.zoffl.android.bot.gateway.speech.SpeechGateway
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.fixtures.mockDispatchers
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkStatic
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class SpeechGatewayTest {
    private fun mockAppContext(): Context = mockk {
        every { getString(any()) } answers { RuntimeEnvironment.getApplication().getString(firstArg()) }
    }

    @Test
    fun availabilityStartStopCancelAndCleanupHandleSuccessAndFailures() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appContext = mockAppContext()
        val context = mockk<Context> { every { applicationContext } returns appContext }
        mockkStatic(SpeechRecognizer::class)
        try {
            val gateway = SpeechGateway(context, mockDispatchers(dispatcher))
            every { SpeechRecognizer.isOnDeviceRecognitionAvailable(appContext) } returns true
            assertTrue(gateway.isAvailable().assertSuccess())
            every { SpeechRecognizer.isOnDeviceRecognitionAvailable(appContext) } throws IllegalStateException("unavailable")
            assertEquals("Could not check offline dictation availability.", gateway.isAvailable().assertFailure())

            assertEquals(Unit, gateway.stop().assertSuccess())
            assertEquals(Unit, gateway.cancel().assertSuccess())

            every { SpeechRecognizer.createOnDeviceSpeechRecognizer(appContext) } throws IllegalStateException("create failed")
            assertEquals("Could not start offline dictation.", gateway.start().assertFailure())

            val failingStartRecognizer = mockk<SpeechRecognizer>(relaxUnitFun = true) {
                every { startListening(any()) } throws IllegalStateException("start failed")
            }
            every { SpeechRecognizer.createOnDeviceSpeechRecognizer(appContext) } returns failingStartRecognizer
            assertEquals("Could not start offline dictation.", gateway.start().assertFailure())

            val activeRecognizer = mockk<SpeechRecognizer>(relaxUnitFun = true)
            every { SpeechRecognizer.createOnDeviceSpeechRecognizer(appContext) } returns activeRecognizer
            assertEquals(Unit, gateway.start().assertSuccess())
            assertEquals(Unit, gateway.stop().assertSuccess())

            every { activeRecognizer.stopListening() } throws IllegalStateException("stop failed")
            assertEquals("Could not finish dictation.", gateway.stop().assertFailure())

            val cancelFailRecognizer = mockk<SpeechRecognizer>(relaxUnitFun = true) {
                every { cancel() } throws IllegalStateException("cancel failed")
            }
            every { SpeechRecognizer.createOnDeviceSpeechRecognizer(appContext) } returns cancelFailRecognizer
            assertEquals(Unit, gateway.start().assertSuccess())
            assertEquals("Could not cancel dictation.", gateway.cancel().assertFailure())

            val destroyFailRecognizer = mockk<SpeechRecognizer>(relaxUnitFun = true) {
                every { cancel() } just Runs
                every { destroy() } throws IllegalStateException("destroy failed")
            }
            every { SpeechRecognizer.createOnDeviceSpeechRecognizer(appContext) } returns destroyFailRecognizer
            assertEquals(Unit, gateway.start().assertSuccess())
            assertEquals("Could not finish dictation.", gateway.cancel().assertFailure())
        } finally {
            unmockkStatic(SpeechRecognizer::class)
        }
    }

    @Test
    fun recognitionListenerEmitsEventsHandlesResultsErrorsAndIgnoresStaleCallbacks() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val appContext = mockAppContext()
        val context = mockk<Context> { every { applicationContext } returns appContext }
        mockkStatic(SpeechRecognizer::class)
        try {
            val gateway = SpeechGateway(context, mockDispatchers(dispatcher))
            val events = mutableListOf<SpeechEvent>()
            val collector = backgroundScope.launch(dispatcher) { gateway.events.collect(events::add) }
            runCurrent()

            val listenerSlot = slot<RecognitionListener>()
            val recognizer = mockk<SpeechRecognizer>(relaxUnitFun = true) {
                every { setRecognitionListener(capture(listenerSlot)) } just Runs
            }
            every { SpeechRecognizer.createOnDeviceSpeechRecognizer(appContext) } returns recognizer

            gateway.start().assertSuccess()
            val firstListener = listenerSlot.captured
            firstListener.onReadyForSpeech(null)
            firstListener.onBeginningOfSpeech()
            firstListener.onRmsChanged(1f)
            firstListener.onBufferReceived(null)
            firstListener.onPartialResults(null)
            firstListener.onEvent(0, null)
            firstListener.onEndOfSpeech()
            firstListener.onResults(Bundle().apply {
                putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf("  hello world  "))
            })
            firstListener.onEndOfSpeech()
            firstListener.onError(SpeechRecognizer.ERROR_AUDIO)
            firstListener.onResults(null)
            runCurrent()

            assertEquals(
                listOf(SpeechEvent.EndOfSpeech, SpeechEvent.Transcript("hello world", null)),
                events,
            )
            events.clear()

            every { recognizer.destroy() } throws IllegalStateException("cleanup boom")
            gateway.start().assertSuccess()
            listenerSlot.captured.onResults(Bundle().apply {
                putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf("second"))
            })
            runCurrent()
            assertEquals(listOf(SpeechEvent.Transcript("second", "Could not finish dictation.")), events)
            events.clear()

            every { recognizer.destroy() } just Runs
            for (bundle in listOf(
                null,
                Bundle(),
                Bundle().apply { putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf()) },
                Bundle().apply { putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf("   ")) },
            )) {
                gateway.start().assertSuccess()
                listenerSlot.captured.onResults(bundle)
                runCurrent()
                assertEquals(SpeechEvent.Error("No speech was recognized. Try again."), events.removeAt(0))
            }

            gateway.start().assertSuccess()
            listenerSlot.captured.onError(SpeechRecognizer.ERROR_AUDIO)
            runCurrent()
            assertEquals(SpeechEvent.Error("Could not record from the microphone."), events.removeAt(0))

            gateway.start().assertSuccess()
            listenerSlot.captured.onError(999)
            runCurrent()
            assertEquals(SpeechEvent.Error("Offline dictation failed. Try again."), events.removeAt(0))
            assertFalse(events.isNotEmpty())
            collector.cancel()
        } finally {
            unmockkStatic(SpeechRecognizer::class)
        }
    }
}
