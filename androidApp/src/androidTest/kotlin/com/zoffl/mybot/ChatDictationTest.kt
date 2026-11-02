package com.zoffl.mybot

import android.Manifest
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.ChatTestScreen as ChatScreen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import androidx.test.filters.LargeTest

class ChatDictationTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun microphoneIsBesideSendAndFollowsDraftAvailability() {
        val state = mutableStateOf(ChatState(phase = ChatPhase.Ready))
        val changingProject = mutableStateOf(false)
        compose.setContent { ChatScreen(state.value, {}, changingProject = changingProject.value) }
        val microphone = compose.onNodeWithContentDescription("Dictate")
        val micBounds = microphone.fetchSemanticsNode().boundsInRoot
        val sendBounds = compose.onNodeWithContentDescription("Send").fetchSemanticsNode().boundsInRoot
        val editorBounds = compose.onNode(hasSetTextAction()).fetchSemanticsNode().boundsInRoot
        assertTrue(micBounds.top >= editorBounds.bottom)
        assertTrue(micBounds.right <= sendBounds.left)
        assertEquals(sendBounds.center.y, micBounds.center.y)
        microphone.assertIsEnabled()
        compose.runOnIdle { state.value = ChatState(phase = ChatPhase.Responding) }
        microphone.assertIsEnabled()
        compose.runOnIdle { changingProject.value = true }
        microphone.assertIsNotEnabled()
        compose.runOnIdle {
            changingProject.value = false
            state.value = ChatState(phase = ChatPhase.Failed)
        }
        microphone.assertIsNotEnabled()
    }

    @Test
    @LargeTest
    fun realOfflineProviderFinishesOrReportsErrorWithoutSubmittingDraft() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.uiAutomation.grantRuntimePermission(instrumentation.targetContext.packageName, Manifest.permission.RECORD_AUDIO)
        val sent = mutableListOf<String>()
        compose.setContent { ChatScreen(ChatState(phase = ChatPhase.Ready), sent::add) }
        val editor = compose.onNode(hasSetTextAction())
        editor.performTextInput("Keep this draft")
        val microphone = compose.onNodeWithContentDescription("Dictate")
        microphone.performClick()
        compose.waitForIdle()
        compose.runOnIdle {
            val stopRecording = compose.runWithoutImplicitWait {
                val node = microphone.fetchSemanticsNode()
                if (node.config[SemanticsProperties.StateDescription] == "Listening") {
                    compose.onNodeWithContentDescription("Send").assertIsNotEnabled()
                    checkNotNull(node.config[SemanticsActions.OnClick].action)
                } else null
            }
            stopRecording?.invoke()
        }
        compose.waitUntil(30_000) {
            microphone.fetchSemanticsNode().config[SemanticsProperties.StateDescription] == "Ready"
        }
        compose.runOnIdle { assertTrue(sent.isEmpty()) }
        val draft = editor.fetchSemanticsNode().config[SemanticsProperties.EditableText].text
        assertTrue(draft.startsWith("Keep this draft"))
        compose.onNodeWithContentDescription("Send").assertIsEnabled()
    }
}
