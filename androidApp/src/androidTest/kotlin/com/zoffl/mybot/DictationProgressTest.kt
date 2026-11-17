package com.zoffl.mybot

import io.mockk.mockk
import io.mockk.every
import android.Manifest
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.SpeechRecognizer
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.Lifecycle
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.di.coroutineModule
import com.zoffl.mybot.di.deviceModule
import com.zoffl.mybot.di.viewModelModule
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.gateway.speech.AndroidDictationRecognizer
import com.zoffl.mybot.ui.chat.DictationSession
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.koin.android.ext.koin.androidContext
import org.koin.compose.KoinIsolatedContext
import org.koin.core.KoinApplication
import org.koin.dsl.koinApplication
import org.koin.core.module.dsl.singleOf
import com.zoffl.mybot.ui.chat.DictationSessions
import org.koin.dsl.module

class DictationProgressTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val recognizer = Recognizer()
    private lateinit var container: KoinApplication

    private fun dictationSessions() = mockk<DictationSessions> { every { create() } answers { DictationSession(mockk<() -> Boolean> { every { this@mockk.invoke() } answers { true } }, mockk<() -> AndroidDictationRecognizer> { every { this@mockk.invoke() } answers { recognizer.mock } }) } }

    @Before
    fun openDependencies() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext.applicationContext
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.RECORD_AUDIO)
        container = koinApplication {
            androidContext(context)
            modules(coroutineModule(), deviceModule(), viewModelModule(), module {
                singleOf(::dictationSessions)
            })
        }
    }

    @After
    fun closeDependencies() {
        compose.activityRule.scenario.close()
        container.close()
    }

    @Test
    fun dictationShowsItsProgressAndInsertsItsFinalResultOnce() {
        val sent = mutableListOf<String>()
        compose.setContent {
            KoinIsolatedContext(container) {
                ChatTestScreen(ChatState(phase = ChatPhase.Ready, cwd = "/projects/dictation-progress"), { sent += it })
            }
        }
        compose.onNode(hasSetTextAction()).performTextInput("Draft")
        compose.onNodeWithContentDescription("Send").assertIsEnabled()
        val microphone = compose.onNodeWithContentDescription("Dictate")
        microphone.performClick()
        microphone.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Listening"))
        compose.onNodeWithContentDescription("Send").assertIsNotEnabled()
        compose.runOnIdle {
            recognizer.listener.onReadyForSpeech(Bundle())
            recognizer.listener.onBeginningOfSpeech()
            recognizer.listener.onRmsChanged(0.5f)
            recognizer.listener.onBufferReceived(byteArrayOf(1, 2))
            recognizer.listener.onPartialResults(results("Unfinished words"))
            recognizer.listener.onEvent(1, Bundle())
        }
        compose.onNodeWithText("Draft").assertExists()
        compose.onNodeWithText("Unfinished words").assertDoesNotExist()
        microphone.performClick()
        microphone.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Finishing dictation"))
        microphone.assertIsNotEnabled()
        compose.onNodeWithContentDescription("Send").assertIsNotEnabled()
        compose.runOnIdle {
            assertEquals(1, recognizer.stops)
            recognizer.listener.onResults(results("spoken words"))
            recognizer.listener.onResults(results("spoken words"))
        }
        microphone.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Ready"))
        compose.onNodeWithText("Draft spoken words").assertExists()
        compose.onNodeWithContentDescription("Send").assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(listOf("Draft spoken words"), sent)
            assertEquals(1, recognizer.destroys)
        }
    }

    @Test
    fun leavingTheChatCancelsDictationAndDiscardsItsLateResult() {
        compose.setContent {
            KoinIsolatedContext(container) {
                ChatTestScreen(ChatState(phase = ChatPhase.Ready, cwd = "/projects/dictation-paused"), {})
            }
        }
        compose.onNode(hasSetTextAction()).performTextInput("Keep this draft")
        compose.onNodeWithContentDescription("Dictate").performClick()
        compose.onNodeWithContentDescription("Dictate")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Listening"))
        compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            recognizer.listener.onResults(results("Late words"))
        }
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.onNodeWithContentDescription("Dictate")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Ready"))
        compose.onNodeWithText("Keep this draft").assertExists()
        compose.onNodeWithText("Late words").assertDoesNotExist()
        compose.onNodeWithContentDescription("Send").assertIsEnabled()
        compose.runOnIdle {
            assertEquals(1, recognizer.cancels)
            assertEquals(1, recognizer.destroys)
        }
    }

    private fun results(text: String) = Bundle().apply {
        putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf(text))
    }

    private class Recognizer {
        lateinit var listener: RecognitionListener
        var stops = 0
        var cancels = 0
        var destroys = 0
        val mock = mockk<AndroidDictationRecognizer> {
            every { start(any()) } answers { listener = firstArg(); Result.Success(Unit) }
            every { stop() } answers { stops++; Result.Success(Unit) }
            every { cancel() } answers { cancels++; Result.Success(Unit) }
            every { destroy() } answers { destroys++; Result.Success(Unit) }
        }
    }
}
