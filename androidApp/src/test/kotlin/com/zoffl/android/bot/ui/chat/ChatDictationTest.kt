package com.zoffl.android.bot.ui.chat

import com.zoffl.android.bot.util.AppDispatchers
import android.app.Application
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import com.zoffl.android.bot.gateway.settings.CredentialKind
import com.zoffl.android.bot.gateway.speech.SpeechEvent
import com.zoffl.android.bot.gateway.speech.SpeechGateway
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.chat.ChatConversationData
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.stateful.chat.mockChatActions
import com.zoffl.android.bot.stateful.device.DeviceControlState
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.stateful.settings.ScreenCredentialState
import com.zoffl.android.bot.stateful.speech.Dictation
import com.zoffl.android.bot.stateful.speech.DictationState
import com.zoffl.android.bot.ui.TestComponentState
import com.zoffl.android.bot.ui.TestComponents
import com.zoffl.android.bot.ui.createChatViewModel
import com.zoffl.android.bot.ui.readyProvider
import com.zoffl.android.bot.ui.readySearch
import com.zoffl.android.bot.util.Result
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlin.test.assertIs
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
import com.zoffl.android.bot.stateful.chat.data

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
class ChatDictationTest {
    private fun ChatViewModel.conversation(): ChatUiState.Conversation = assertIs(state.value)

    @Test
    fun recognizedSpeechIsRetainedWhileStopAwaitsItsReceipt() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val gateway = SpeechScenario()
        val service = readyComponents()
        val dictation = Dictation(gateway.mock, service.permissions, AppDispatchers())
        service.update { it.copy(chat = ChatState.Responding(it.chat.data)) }
        val receipt = CompletableDeferred<Boolean>()
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service,
            actions = mockChatActions({}, null, {}, stop = { receipt.await() }), dictation = dictation)
        val store = ViewModelStore().apply { put("chat", model) }
        try {
            runCurrent()
            model.toggleDictation()
            runCurrent()
            val stopping = backgroundScope.async(start = CoroutineStart.UNDISPATCHED) { model.stop() }
            service.update { it.copy(chat = ChatState.Responding(it.chat.data, stopping = true)) }
            runCurrent()
            assertFalse(model.conversation().topBar.stopEnabled)
            assertIs<DictationState.Listening>(model.conversation().composer.dictation)
            gateway.transcript("spoken text")
            runCurrent()
            val transcript = requireNotNull(assertIs<DictationState.Idle>(model.conversation().composer.dictation).transcript)
            assertEquals("spoken text", transcript.text)
            assertTrue(model.consumeDictation(transcript.id))
            runCurrent()
            assertNull(assertIs<DictationState.Idle>(model.conversation().composer.dictation).transcript)
            receipt.complete(true)
            stopping.await().assertSuccess()
            service.update { it.copy(chat = ChatState.Responding(it.chat.data, stopping = false)) }
            runCurrent()
            assertTrue(model.conversation().topBar.stopEnabled)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test
    fun consumingATranscriptUnblocksSending() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val gateway = SpeechScenario()
        val service = readyComponents()
        val dictation = Dictation(gateway.mock, service.permissions, AppDispatchers())
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service, actions = mockChatActions({}, null, {}), dictation = dictation)
        val store = ViewModelStore().apply { put("chat", model) }
        try {
            runCurrent()
            model.toggleDictation()
            runCurrent()
            assertFalse(model.conversation().composer.sendEnabled)
            assertIs<DictationState.Listening>(model.conversation().composer.dictation)
            gateway.transcript("world")
            runCurrent()
            val transcript = requireNotNull(assertIs<DictationState.Idle>(model.conversation().composer.dictation).transcript)
            assertEquals("world", transcript.text)
            assertFalse(model.conversation().composer.sendEnabled)
            assertFalse(model.consumeDictation("wrong-id"))
            assertEquals(transcript, assertIs<DictationState.Idle>(model.conversation().composer.dictation).transcript)
            assertTrue(model.consumeDictation(transcript.id))
            runCurrent()
            assertNull(assertIs<DictationState.Idle>(model.conversation().composer.dictation).transcript)
            assertTrue(model.conversation().composer.sendEnabled)
            assertIs<DictationState.Idle>(model.conversation().composer.dictation)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test
    fun switchingContextCancelsDictationAndRejectsLateRecognitionResults() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val gateway = SpeechScenario()
        val service = readyComponents()
        val dictation = Dictation(gateway.mock, service.permissions, AppDispatchers())
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service, actions = mockChatActions({}, null, {}),
            dictation = dictation)
        val store = ViewModelStore().apply { put("chat", model) }
        try {
            runCurrent()
            model.toggleDictation()
            runCurrent()
            assertIs<DictationState.Listening>(model.conversation().composer.dictation)
            service.update { it.copy(chat = ChatState.Ready(ChatConversationData(cwd = "/projects/second"))) }
            runCurrent()
            assertFalse(model.conversation().composer.dictationEnabled)
            gateway.transcript("Late result")
            runCurrent()
            assertNull(assertIs<DictationState.Idle>(model.conversation().composer.dictation).transcript)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test
    fun contextChangeRejectsTranscriptBeforeTheCancellationCollectorRuns() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val gateway = SpeechScenario()
        val service = readyComponents()
        val dictation = Dictation(gateway.mock, service.permissions, AppDispatchers())
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service, actions = mockChatActions({}, null, {}),
            dictation = dictation)
        val store = ViewModelStore().apply { put("chat", model) }
        try {
            runCurrent()
            model.toggleDictation()
            runCurrent()
            service.update { it.copy(chat = ChatState.Ready(ChatConversationData(cwd = "/projects/second"))) }
            gateway.transcript("Wrong context")
            runCurrent()
            assertNull(assertIs<DictationState.Idle>(model.conversation().composer.dictation).transcript)
            assertFalse(model.conversation().composer.dictationEnabled)
        } finally { store.clear(); Dispatchers.resetMain() }
    }

    @Test
    fun clearingTheViewModelCancelsActiveDictation() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val gateway = SpeechScenario()
        val service = readyComponents()
        val dictation = Dictation(gateway.mock, service.permissions, AppDispatchers())
        val model = createChatViewModel(SavedStateHandle(), "/projects/first", service,
            actions = mockChatActions({}, null, {}), dictation = dictation)
        val store = ViewModelStore().apply { put("chat", model) }
        try {
            runCurrent()
            model.toggleDictation()
            runCurrent()
            assertIs<DictationState.Listening>(dictation.state.value)

            store.clear()
            runCurrent()

            assertTrue(gateway.cancelled)
            assertIs<DictationState.Idle>(dictation.state.value)
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    private fun readyComponents() = TestComponents(TestComponentState(
        chat = ChatState.Ready(ChatConversationData(cwd = "/projects/first")),
        searchSettings = readySearch(), provider = readyProvider(),
        device = Readiness.Ready(DeviceControlState()),
        credentialStatus = Readiness.Ready(ScreenCredentialState(CredentialKind.Pin)),
    ))

    private class SpeechScenario {
        private val stream = MutableSharedFlow<SpeechEvent>(extraBufferCapacity = 64)
        var starts = 0
        var cancelled = false
        val mock = mockk<SpeechGateway> {
            every { events } returns stream
            coEvery { isAvailable() } returns Result.Success(true)
            coEvery { start() } coAnswers {
                starts++
                Result.Success(Unit)
            }
            coEvery { stop() } returns Result.Success(Unit)
            coEvery { cancel() } coAnswers { cancelled = true; Result.Success(Unit) }
        }

        fun transcript(text: String) {
            check(stream.tryEmit(SpeechEvent.Transcript(text)))
        }
    }
}
