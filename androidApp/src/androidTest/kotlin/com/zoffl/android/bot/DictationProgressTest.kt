package com.zoffl.android.bot

import android.Manifest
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
import com.zoffl.android.bot.di.coroutineModule
import com.zoffl.android.bot.di.deviceModule
import com.zoffl.android.bot.di.viewModelModule
import com.zoffl.android.bot.fixtures.mockPermissions
import com.zoffl.android.bot.gateway.speech.SpeechEvent
import com.zoffl.android.bot.gateway.speech.SpeechGateway
import com.zoffl.android.bot.stateful.chat.ChatConversationData
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.util.Result
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.koin.android.ext.koin.androidContext
import org.koin.compose.KoinIsolatedContext
import org.koin.core.KoinApplication
import org.koin.core.module.dsl.singleOf
import org.koin.dsl.koinApplication
import org.koin.dsl.module

class DictationProgressTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val speech = SpeechScenario()
    private lateinit var container: KoinApplication

    private fun speechGateway(): SpeechGateway = speech.mock
    private fun appPermissions() = mockPermissions()

    @Before
    fun openDependencies() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext.applicationContext
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.RECORD_AUDIO)
        container = koinApplication {
            androidContext(context)
            modules(coroutineModule(), deviceModule(), viewModelModule(), module {
                singleOf(::appPermissions)
                singleOf(::speechGateway)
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
                ChatTestScreen(ChatState.Ready(ChatConversationData(cwd = "/projects/dictation-progress")), { sent += it })
            }
        }
        compose.onNode(hasSetTextAction()).performTextInput("Draft")
        compose.onNodeWithContentDescription("Send").assertIsEnabled()
        val microphone = compose.onNodeWithContentDescription("Dictate")
        microphone.performClick()
        microphone.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Listening"))
        compose.onNodeWithContentDescription("Send").assertIsNotEnabled()
        compose.onNodeWithText("Draft").assertExists()
        microphone.performClick()
        microphone.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Finishing dictation"))
        microphone.assertIsNotEnabled()
        compose.onNodeWithContentDescription("Send").assertIsNotEnabled()
        compose.runOnIdle {
            assertEquals(1, speech.stops)
            speech.transcript("spoken words")
            speech.transcript("spoken words")
        }
        microphone.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Ready"))
        compose.onNodeWithText("Draft spoken words").assertExists()
        compose.onNodeWithContentDescription("Send").assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(listOf("Draft spoken words"), sent)
        }
    }

    @Test
    fun leavingTheChatCancelsDictationAndDiscardsItsLateResult() {
        compose.setContent {
            KoinIsolatedContext(container) {
                ChatTestScreen(ChatState.Ready(ChatConversationData(cwd = "/projects/dictation-paused")), {})
            }
        }
        compose.onNode(hasSetTextAction()).performTextInput("Keep this draft")
        compose.onNodeWithContentDescription("Dictate").performClick()
        compose.onNodeWithContentDescription("Dictate")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Listening"))
        compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            speech.transcript("Late words")
        }
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.onNodeWithContentDescription("Dictate")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Ready"))
        compose.onNodeWithText("Keep this draft").assertExists()
        compose.onNodeWithText("Late words").assertDoesNotExist()
        compose.onNodeWithContentDescription("Send").assertIsEnabled()
        compose.runOnIdle {
            assertEquals(1, speech.cancels)
        }
    }

    private class SpeechScenario {
        private val stream = MutableSharedFlow<SpeechEvent>(extraBufferCapacity = 64)
        var stops = 0
        var cancels = 0
        val mock = mockk<SpeechGateway> {
            every { events } returns stream
            coEvery { isAvailable() } returns Result.Success(true)
            coEvery { start() } returns Result.Success(Unit)
            coEvery { stop() } coAnswers {
                stops++
                Result.Success(Unit)
            }
            coEvery { cancel() } coAnswers {
                cancels++
                Result.Success(Unit)
            }
        }

        fun transcript(text: String) {
            check(stream.tryEmit(SpeechEvent.Transcript(text)))
        }
    }
}
