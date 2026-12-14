package com.zoffl.mybot.ui.chat

import android.app.Application
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.gateway.speech.SpeechEvent
import com.zoffl.mybot.gateway.speech.SpeechGateway
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.stateful.chat.ChatControl
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatPrompt
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.stateful.chat.mockChatActions
import com.zoffl.mybot.stateful.device.DeviceControlState
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.settings.CredentialKind
import com.zoffl.mybot.stateful.settings.ScreenCredentialState
import com.zoffl.mybot.stateful.speech.Dictation
import com.zoffl.mybot.stateful.speech.DictationPhase
import com.zoffl.mybot.ui.TestComponentState
import com.zoffl.mybot.ui.TestComponents
import com.zoffl.mybot.ui.createChatViewModel
import com.zoffl.mybot.ui.readyProvider
import com.zoffl.mybot.ui.readySearch
import com.zoffl.mybot.util.Result
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
class ChatDictationTest {
    @Test
    fun recognizedSpeechIsRetainedWhileStopAwaitsItsReceipt() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val gateway = SpeechScenario()
        val dictation = Dictation(gateway.mock)
        val service = readyComponents()
        service.update { it.copy(chat = it.chat.copy(phase = ChatPhase.Responding)) }
        val receipt = CompletableDeferred<Boolean>()
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service,
            actions = mockChatActions({}, null, {}, control = { receipt.await() }), dictation = dictation)
        val store = ViewModelStore().apply { put("chat", model) }
        try {
            runCurrent()
            model.setDictationResumed(true)
            model.toggleDictation()
            runCurrent()
            val stopping = backgroundScope.async(start = CoroutineStart.UNDISPATCHED) { model.stop() }
            service.update { it.copy(chat = it.chat.copy(pendingControl = ChatControl.Stop)) }
            runCurrent()
            assertFalse(model.state.value.canStop())
            assertEquals(DictationPhase.Listening, model.state.value.dictation.phase)
            gateway.transcript("spoken text")
            runCurrent()
            val transcript = requireNotNull(model.state.value.dictation.transcript)
            assertEquals("spoken text", transcript.text)
            assertTrue(model.consumeDictation(transcript.id))
            runCurrent()
            assertNull(model.state.value.dictation.transcript)
            receipt.complete(true)
            stopping.await().assertSuccess()
            service.update { it.copy(chat = it.chat.copy(pendingControl = null)) }
            runCurrent()
            assertTrue(model.state.value.canStop())
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test
    fun consumingATranscriptUnblocksSending() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val gateway = SpeechScenario()
        val dictation = Dictation(gateway.mock)
        val service = readyComponents()
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service, actions = mockChatActions({}, null, {}), dictation = dictation)
        val store = ViewModelStore().apply { put("chat", model) }
        try {
            runCurrent()
            model.setDictationResumed(true)
            model.toggleDictation()
            model.send(ChatPrompt("Hello", emptyList())).assertFailure()
            runCurrent()
            assertEquals(DictationPhase.Listening, model.state.value.dictation.phase)
            gateway.transcript("world")
            runCurrent()
            val transcript = requireNotNull(model.state.value.dictation.transcript)
            assertEquals("world", transcript.text)
            assertFalse(model.state.value.canSend())
            assertFalse(model.consumeDictation("wrong-id"))
            assertEquals(transcript, model.state.value.dictation.transcript)
            assertTrue(model.consumeDictation(transcript.id))
            runCurrent()
            assertNull(model.state.value.dictation.transcript)
            assertTrue(model.state.value.canSend())
            assertEquals(DictationPhase.Idle, model.state.value.dictation.phase)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test
    fun switchingContextCancelsDictationAndRejectsLateRecognitionResults() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val gateway = SpeechScenario()
        val dictation = Dictation(gateway.mock)
        val service = readyComponents()
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service, actions = mockChatActions({}, null, {}),
            dictation = dictation)
        val store = ViewModelStore().apply { put("chat", model) }
        try {
            runCurrent()
            model.setDictationResumed(true)
            model.toggleDictation()
            runCurrent()
            assertEquals(DictationPhase.Listening, model.state.value.dictation.phase)
            service.update { it.copy(chat = ChatState(phase = ChatPhase.Ready, cwd = "/projects/second")) }
            runCurrent()
            assertTrue(gateway.cancelled)
            assertFalse(model.state.value.canToggleDictation())
            gateway.transcript("Late result")
            runCurrent()
            assertNull(model.state.value.dictation.transcript)
            assertEquals(DictationPhase.Idle, model.state.value.dictation.phase)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test
    fun contextChangeRejectsTranscriptBeforeTheCancellationCollectorRuns() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val gateway = SpeechScenario()
        val dictation = Dictation(gateway.mock)
        val service = readyComponents()
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service, actions = mockChatActions({}, null, {}),
            dictation = dictation)
        val store = ViewModelStore().apply { put("chat", model) }
        try {
            runCurrent()
            model.setDictationResumed(true)
            model.toggleDictation()
            runCurrent()
            service.update { it.copy(chat = ChatState(phase = ChatPhase.Ready, cwd = "/projects/second")) }
            gateway.transcript("Wrong context")
            runCurrent()
            assertNull(model.state.value.dictation.transcript)
            assertFalse(model.state.value.canToggleDictation())
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test
    fun clearingTheViewModelCancelsActiveDictation() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val gateway = SpeechScenario()
        val dictation = Dictation(gateway.mock)
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", readyComponents(),
            actions = mockChatActions({}, null, {}), dictation = dictation)
        val store = ViewModelStore().apply { put("chat", model) }
        try {
            runCurrent()
            model.setDictationResumed(true)
            model.toggleDictation()
            assertEquals(DictationPhase.Listening, dictation.state.value.phase)

            store.clear()

            assertTrue(gateway.cancelled)
            assertEquals(DictationPhase.Idle, dictation.state.value.phase)
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    private fun readyComponents() = TestComponents(TestComponentState(
        chat = ChatState(phase = ChatPhase.Ready, cwd = "/projects/first"),
        searchSettings = readySearch(), provider = readyProvider(),
        device = Readiness.Ready(DeviceControlState()),
        credentialStatus = Readiness.Ready(ScreenCredentialState(CredentialKind.Pin)),
    ))

    private class SpeechScenario {
        private val stream = MutableSharedFlow<SpeechEvent>(extraBufferCapacity = 64)
        private var lastRequestId = ""
        var starts = 0
        var cancelled = false
        val mock = mockk<SpeechGateway> {
            every { events } returns stream
            every { isAvailable() } returns Result.Success(true)
            every { hasMicrophonePermission() } returns true
            every { start(any()) } answers {
                lastRequestId = firstArg()
                starts++
                Result.Success(Unit)
            }
            every { stop(any()) } returns Result.Success(Unit)
            every { cancel() } answers { cancelled = true; Result.Success(Unit) }
        }

        fun transcript(text: String) {
            check(stream.tryEmit(SpeechEvent.Transcript(lastRequestId, text)))
        }
    }
}
