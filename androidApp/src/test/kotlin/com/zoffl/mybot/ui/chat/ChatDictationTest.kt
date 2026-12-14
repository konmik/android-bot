package com.zoffl.mybot.ui.chat

import android.app.Application
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.gateway.speech.SpeechEvent
import com.zoffl.mybot.gateway.speech.SpeechGateway
import com.zoffl.mybot.stateful.chat.ChatControl
import com.zoffl.mybot.stateful.chat.ChatPhase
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
            actions = mockChatActions({}, null, {}, control = { receipt.await() }), dictation = dictation, hasMicrophonePermission = { true })
        val store = ViewModelStore().apply { put("chat", model) }
        try {
            model.editPrompt("Keep")
            runCurrent()
            model.setDictationResumed(true)
            model.toggleDictation()
            runCurrent()
            model.stop()
            runCurrent()
            assertFalse(model.state.value.canStopChat())
            service.update { it.copy(chat = it.chat.copy(pendingControl = ChatControl.Stop)) }
            runCurrent()
            assertEquals(DictationPhase.Listening, model.state.value.composer.dictation.phase)
            gateway.transcript("spoken text")
            runCurrent()
            val transcript = requireNotNull(model.state.value.composer.dictation.transcript)
            assertEquals("spoken text", transcript.text)
            assertTrue(model.applyDictation(transcript.id, "Keep", "Keep spoken text"))
            assertEquals("Keep spoken text", model.state.value.composer.draft.text)
            assertNull(model.state.value.composer.dictation.transcript)
            receipt.complete(true)
            service.update { it.copy(chat = it.chat.copy(pendingControl = null)) }
            runCurrent()
            assertTrue(model.state.value.canStopChat())
            assertEquals("Keep spoken text", model.state.value.composer.draft.text)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test
    fun typedTranscriptUpdatesTheComposerWithoutPermissionRequests() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val gateway = SpeechScenario()
        val dictation = Dictation(gateway.mock)
        val service = readyComponents()
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service, actions = mockChatActions({}, null, {}), dictation = dictation, hasMicrophonePermission = { true })
        val store = ViewModelStore().apply { put("chat", model) }
        try {
            model.editPrompt("Hello")
            runCurrent()
            model.setDictationResumed(true)
            model.toggleDictation()
            assertFalse(model.submit())
            runCurrent()
            assertEquals(DictationPhase.Listening, model.state.value.composer.dictation.phase)
            gateway.transcript("world")
            runCurrent()
            val transcript = requireNotNull(model.state.value.composer.dictation.transcript)
            assertEquals("world", transcript.text)
            assertFalse(model.state.value.canSendDraft())
            model.editPrompt("Hello again")
            assertFalse(model.applyDictation(transcript.id, "Hello", "Hello world"))
            assertEquals("Hello again", model.state.value.composer.draft.text)
            assertEquals(transcript, model.state.value.composer.dictation.transcript)
            assertTrue(model.applyDictation(transcript.id, "Hello again", "Hello again world"))
            assertEquals("Hello again world", model.state.value.composer.draft.text)
            assertNull(model.state.value.composer.dictation.transcript)
            assertTrue(model.state.value.canSendDraft())
            assertEquals(DictationPhase.Idle, model.state.value.composer.dictation.phase)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test
    fun switchingContextCancelsDictationAndRejectsLateRecognitionResults() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val gateway = SpeechScenario()
        val dictation = Dictation(gateway.mock)
        val service = readyComponents()
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service, actions = mockChatActions({}, null, {}),
            dictation = dictation, hasMicrophonePermission = { true })
        val store = ViewModelStore().apply { put("chat", model) }
        try {
            model.editPrompt("Keep")
            runCurrent()
            model.setDictationResumed(true)
            model.toggleDictation()
            runCurrent()
            assertEquals(DictationPhase.Listening, model.state.value.composer.dictation.phase)
            service.update { it.copy(chat = ChatState(phase = ChatPhase.Ready, cwd = "/projects/second")) }
            runCurrent()
            assertTrue(gateway.cancelled)
            assertFalse(model.state.value.canToggleDictation())
            gateway.transcript("Late result")
            runCurrent()
            assertNull(model.state.value.composer.dictation.transcript)
            assertEquals("Keep", model.state.value.composer.draft.text)
            assertEquals(DictationPhase.Idle, model.state.value.composer.dictation.phase)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test
    fun contextChangeRejectsTranscriptBeforeTheCancellationCollectorRuns() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val gateway = SpeechScenario()
        val dictation = Dictation(gateway.mock)
        val service = readyComponents()
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service, actions = mockChatActions({}, null, {}),
            dictation = dictation, hasMicrophonePermission = { true })
        val store = ViewModelStore().apply { put("chat", model) }
        try {
            model.editPrompt("Keep")
            runCurrent()
            model.setDictationResumed(true)
            model.toggleDictation()
            runCurrent()
            service.update { it.copy(chat = ChatState(phase = ChatPhase.Ready, cwd = "/projects/second")) }
            gateway.transcript("Wrong context")
            runCurrent()
            assertNull(model.state.value.composer.dictation.transcript)
            assertEquals("Keep", model.state.value.composer.draft.text)
            assertFalse(model.state.value.canToggleDictation())
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test
    fun clearingTheViewModelCancelsActiveDictation() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val gateway = SpeechScenario()
        val dictation = Dictation(gateway.mock)
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", readyComponents(),
            actions = mockChatActions({}, null, {}), dictation = dictation, hasMicrophonePermission = { true })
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
