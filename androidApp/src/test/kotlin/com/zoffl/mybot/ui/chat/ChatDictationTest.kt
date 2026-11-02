package com.zoffl.mybot.ui.chat

import com.zoffl.mybot.gateway.speech.AndroidDictationRecognizer
import io.mockk.mockk
import io.mockk.every

import com.zoffl.mybot.util.assertSuccess

import android.app.Application
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.SpeechRecognizer
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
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
    fun permissionAndTypedTranscriptUpdateTheComposerWithoutComposeCallbacks() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val recognizer = RecognizerScenario()
        val dictation = DictationSession(mockk<() -> Boolean> { every { this@mockk.invoke() } answers { true } }, mockk<() -> AndroidDictationRecognizer> { every { this@mockk.hint(AndroidDictationRecognizer::class).invoke() } answers { recognizer.mock } })
        val service = readyComponents()
        val model = createChatViewModel(SavedStateHandle(), "first", service, actions = mockChatActions({}, null, {}), dictation = dictation)
        val store = ViewModelStore().apply { put("chat", model) }
        try {
            model.editPrompt(TextFieldValue("Hello", TextRange(5)))
            model.setDictationResumed(true)
            model.toggleDictation()
            assertFalse(model.canSubmit())
            runCurrent()
            assertTrue(model.state.value.assertSuccess().dictation.requestPermission)
            assertTrue(model.state.value.assertSuccess().composer.dictating)
            model.consumeDictationPermissionRequest()
            runCurrent()
            assertFalse(model.state.value.assertSuccess().dictation.requestPermission)
            model.dictationPermissionResult(true)
            runCurrent()
            assertEquals(DictationPhase.Listening, model.state.value.assertSuccess().dictation.phase)
            recognizer.transcript("world")
            runCurrent()
            assertEquals("Hello world", model.state.value.assertSuccess().composer.prompt.text)
            assertFalse(model.state.value.assertSuccess().composer.dictating)
            assertTrue(model.canSubmit())
            model.dictationPermissionResult(false)
            assertEquals(DictationPhase.Idle, model.state.value.assertSuccess().dictation.phase)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test
    fun switchingContextCancelsDictationAndRejectsLateRecognitionResults() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val recognizer = RecognizerScenario()
        val dictation = DictationSession(mockk<() -> Boolean> { every { this@mockk.invoke() } answers { true } }, mockk<() -> AndroidDictationRecognizer> { every { this@mockk.hint(AndroidDictationRecognizer::class).invoke() } answers { recognizer.mock } })
        val service = readyComponents()
        val model = createChatViewModel(SavedStateHandle(), "first", service, actions = mockChatActions({}, null, {}),
            dictation = dictation, hasMicrophonePermission = { true })
        val store = ViewModelStore().apply { put("chat", model) }
        try {
            model.editPrompt(TextFieldValue("Keep"))
            model.setDictationResumed(true)
            model.toggleDictation()
            runCurrent()
            assertEquals(DictationPhase.Listening, model.state.value.assertSuccess().dictation.phase)
            service.update { it.copy(chat = ChatState(phase = ChatPhase.Ready, sessionId = "second")) }
            runCurrent()
            assertTrue(recognizer.cancelled)
            assertTrue(recognizer.destroyed)
            assertFalse(model.state.value.assertSuccess().canDictate)
            recognizer.transcript("Late result")
            runCurrent()
            assertEquals("Keep", model.state.value.assertSuccess().composer.prompt.text)
            assertEquals(DictationPhase.Idle, model.state.value.assertSuccess().dictation.phase)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test
    fun contextChangeRejectsTranscriptBeforeTheCancellationCollectorRuns() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val recognizer = RecognizerScenario()
        val dictation = DictationSession(mockk<() -> Boolean> { every { this@mockk.invoke() } answers { true } }, mockk<() -> AndroidDictationRecognizer> { every { this@mockk.hint(AndroidDictationRecognizer::class).invoke() } answers { recognizer.mock } })
        val service = readyComponents()
        val model = createChatViewModel(SavedStateHandle(), "first", service, actions = mockChatActions({}, null, {}),
            dictation = dictation, hasMicrophonePermission = { true })
        val store = ViewModelStore().apply { put("chat", model) }
        try {
            model.editPrompt(TextFieldValue("Keep"))
            model.setDictationResumed(true)
            model.toggleDictation()
            runCurrent()
            service.update { it.copy(chat = ChatState(phase = ChatPhase.Ready, sessionId = "second")) }
            recognizer.transcript("Wrong context")
            runCurrent()
            assertEquals("Keep", model.state.value.assertSuccess().composer.prompt.text)
            assertFalse(model.state.value.assertSuccess().canDictate)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test
    fun contextChangeBlocksPermissionAndResumeBeforeTheEligibilityCollectorRuns() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val recognizer = RecognizerScenario()
        val dictation = DictationSession(mockk<() -> Boolean> { every { this@mockk.invoke() } answers { true } }, mockk<() -> AndroidDictationRecognizer> { every { this@mockk.hint(AndroidDictationRecognizer::class).invoke() } answers { recognizer.mock } })
        val service = readyComponents()
        val model = createChatViewModel(SavedStateHandle(), "first", service, actions = mockChatActions({}, null, {}), dictation = dictation)
        val store = ViewModelStore().apply { put("chat", model) }
        try {
            model.setDictationResumed(true)
            model.toggleDictation()
            service.update { it.copy(chat = ChatState(phase = ChatPhase.Ready, sessionId = "second")) }
            model.dictationPermissionResult(true)
            assertEquals(0, recognizer.starts)
            runCurrent()
            assertEquals(DictationPhase.Idle, dictation.state.value.phase)
            service.update { it.copy(chat = ChatState(phase = ChatPhase.Ready, sessionId = "first")) }
            runCurrent()
            model.toggleDictation()
            model.setDictationResumed(false)
            model.dictationPermissionResult(true)
            assertEquals(DictationPhase.AwaitingPermission, dictation.state.value.phase)
            service.update { it.copy(chat = ChatState(phase = ChatPhase.Ready, sessionId = "second")) }
            model.setDictationResumed(true)
            assertEquals(0, recognizer.starts)
            runCurrent()
            assertEquals(DictationPhase.Idle, dictation.state.value.phase)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    private fun readyComponents() = TestComponents(TestComponentState(
        chat = ChatState(phase = ChatPhase.Ready, sessionId = "first"),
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
