package com.zoffl.mybot.ui.chat

import com.zoffl.mybot.gateway.speech.AndroidDictationRecognizer
import io.mockk.mockk
import io.mockk.every


import android.app.Application
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.SpeechRecognizer
import androidx.compose.ui.text.TextRange
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.stateful.chat.mockChatActions
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.stateful.device.DeviceControlState
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.stateful.settings.CredentialKind
import com.zoffl.mybot.stateful.settings.ScreenCredentialState
import com.zoffl.mybot.ui.TestComponentState
import com.zoffl.mybot.ui.TestComponents
import com.zoffl.mybot.ui.createChatViewModel
import com.zoffl.mybot.ui.readyProvider
import com.zoffl.mybot.ui.readySearch
import kotlinx.coroutines.CompletableDeferred
import com.zoffl.mybot.stateful.chat.ChatControl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        val recognizer = RecognizerScenario()
        val dictation = DictationSession(mockk<() -> Boolean> { every { this@mockk.invoke() } returns true },
            mockk<() -> AndroidDictationRecognizer> { every { this@mockk.hint(AndroidDictationRecognizer::class).invoke() } returns recognizer.mock })
        val service = readyComponents()
        service.update { it.copy(chat = it.chat.copy(phase = ChatPhase.Responding)) }
        val receipt = CompletableDeferred<Boolean>()
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service,
            actions = mockChatActions({}, null, {}, control = { receipt.await() }), dictation = dictation, hasMicrophonePermission = { true })
        val store = ViewModelStore().apply { put("chat", model) }
        try {
            model.editPrompt(ChatDraftPrompt("Keep", TextRange(4)))
            model.setDictationResumed(true)
            model.toggleDictation()
            runCurrent()
            model.stop()
            runCurrent()
            assertFalse(model.state.value.let { it.topBar.control == ChatControl.Stop && it.isChatControlEnabled() })
            service.update { it.copy(chat = it.chat.copy(pendingControl = ChatControl.Stop)) }
            runCurrent()
            assertEquals(DictationPhase.Listening, dictation.state.value.phase)
            recognizer.transcript("spoken text")
            runCurrent()
            assertEquals("Keep spoken text", model.state.value.composer.draft.prompt.text)
            receipt.complete(true)
            service.update { it.copy(chat = it.chat.copy(pendingControl = null)) }
            runCurrent()
            assertTrue(model.state.value.let { it.topBar.control == ChatControl.Stop && it.isChatControlEnabled() })
            assertEquals("Keep spoken text", model.state.value.composer.draft.prompt.text)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test
    fun typedTranscriptUpdatesTheComposerWithoutPermissionRequests() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val recognizer = RecognizerScenario()
        val dictation = DictationSession(mockk<() -> Boolean> { every { this@mockk.invoke() } answers { true } }, mockk<() -> AndroidDictationRecognizer> { every { this@mockk.hint(AndroidDictationRecognizer::class).invoke() } answers { recognizer.mock } })
        val service = readyComponents()
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service, actions = mockChatActions({}, null, {}), dictation = dictation, hasMicrophonePermission = { true })
        val store = ViewModelStore().apply { put("chat", model) }
        try {
            model.editPrompt(ChatDraftPrompt("Hello", TextRange(5)))
            model.setDictationResumed(true)
            model.toggleDictation()
            assertFalse(model.canSubmitNow())
            runCurrent()
            assertEquals(DictationPhase.Listening, dictation.state.value.phase)
            recognizer.transcript("world")
            runCurrent()
            assertEquals("Hello world", model.state.value.composer.draft.prompt.text)
            assertTrue(model.canSubmitNow())
            assertEquals(DictationPhase.Idle, dictation.state.value.phase)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test
    fun switchingContextCancelsDictationAndRejectsLateRecognitionResults() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val recognizer = RecognizerScenario()
        val dictation = DictationSession(mockk<() -> Boolean> { every { this@mockk.invoke() } answers { true } }, mockk<() -> AndroidDictationRecognizer> { every { this@mockk.hint(AndroidDictationRecognizer::class).invoke() } answers { recognizer.mock } })
        val service = readyComponents()
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service, actions = mockChatActions({}, null, {}),
            dictation = dictation, hasMicrophonePermission = { true })
        val store = ViewModelStore().apply { put("chat", model) }
        try {
            model.editPrompt(ChatDraftPrompt("Keep"))
            model.setDictationResumed(true)
            model.toggleDictation()
            runCurrent()
            assertEquals(DictationPhase.Listening, dictation.state.value.phase)
            service.update { it.copy(chat = ChatState(phase = ChatPhase.Ready, cwd = "/projects/second")) }
            runCurrent()
            assertTrue(recognizer.cancelled)
            assertTrue(recognizer.destroyed)
            assertFalse(model.state.value.canDictateChatPrompt())
            recognizer.transcript("Late result")
            runCurrent()
            assertEquals("Keep", model.state.value.composer.draft.prompt.text)
            assertEquals(DictationPhase.Idle, dictation.state.value.phase)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test
    fun contextChangeRejectsTranscriptBeforeTheCancellationCollectorRuns() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val recognizer = RecognizerScenario()
        val dictation = DictationSession(mockk<() -> Boolean> { every { this@mockk.invoke() } answers { true } }, mockk<() -> AndroidDictationRecognizer> { every { this@mockk.hint(AndroidDictationRecognizer::class).invoke() } answers { recognizer.mock } })
        val service = readyComponents()
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service, actions = mockChatActions({}, null, {}),
            dictation = dictation, hasMicrophonePermission = { true })
        val store = ViewModelStore().apply { put("chat", model) }
        try {
            model.editPrompt(ChatDraftPrompt("Keep"))
            model.setDictationResumed(true)
            model.toggleDictation()
            runCurrent()
            service.update { it.copy(chat = ChatState(phase = ChatPhase.Ready, cwd = "/projects/second")) }
            recognizer.transcript("Wrong context")
            runCurrent()
            assertEquals("Keep", model.state.value.composer.draft.prompt.text)
            assertFalse(model.state.value.canDictateChatPrompt())
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test
    fun clearingTheViewModelCancelsActiveDictation() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val recognizer = RecognizerScenario()
        val dictation = DictationSession(
            mockk<() -> Boolean> { every { this@mockk.invoke() } returns true },
            mockk<() -> AndroidDictationRecognizer> { every { this@mockk.hint(AndroidDictationRecognizer::class).invoke() } returns recognizer.mock },
        )
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", readyComponents(),
            actions = mockChatActions({}, null, {}), dictation = dictation, hasMicrophonePermission = { true })
        val store = ViewModelStore().apply { put("chat", model) }
        try {
            model.setDictationResumed(true)
            model.toggleDictation()
            assertEquals(DictationPhase.Listening, dictation.state.value.phase)

            store.clear()

            assertTrue(recognizer.cancelled)
            assertTrue(recognizer.destroyed)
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

    private class RecognizerScenario {
        private lateinit var listener: RecognitionListener
        var starts = 0
        var cancelled = false
        var destroyed = false
        val mock = mockk<AndroidDictationRecognizer> {
            every { start(any()) } answers {
                listener = firstArg()
                starts++
                Result.Success(Unit)
            }
            every { stop() } returns Result.Success(Unit)
            every { cancel() } answers { cancelled = true; Result.Success(Unit) }
            every { destroy() } answers { destroyed = true; Result.Success(Unit) }
        }

        fun transcript(text: String) = listener.onResults(Bundle().apply {
            putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf(text))
        })
    }
}
