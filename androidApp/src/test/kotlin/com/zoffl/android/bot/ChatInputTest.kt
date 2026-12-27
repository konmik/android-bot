package com.zoffl.android.bot

import android.app.Application
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.junit.rules.RuleChain
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.fixtures.mockPermissions
import com.zoffl.android.bot.gateway.runtime.ChatRole
import com.zoffl.android.bot.gateway.speech.SpeechGateway
import com.zoffl.android.bot.stateful.speech.Dictation
import kotlinx.coroutines.flow.emptyFlow
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import com.zoffl.android.bot.fixtures.fixtureChat
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.zoffl.android.bot.stateful.chat.mockChatActions
import com.zoffl.android.bot.ui.chat.ChatScreen as UiChatScreen
import com.zoffl.android.bot.ui.chat.ChatViewModel
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.stateful.chat.ChatConversationData
import com.zoffl.android.bot.stateful.chat.ChatMessage
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.ChatTestScreen as ChatScreen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import com.zoffl.android.bot.stateful.chat.data

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h915dp-xxhdpi")
class ChatInputTest {
    private val compose = createComposeRule()
    @get:Rule val robolectricRules: RuleChain = robolectricComposeRules(compose)

    @Test
    fun clearControlIsAvailableInAReadyChat() {
        compose.setContent { ChatScreen(ChatState.Ready(), {}) }
        compose.onNodeWithContentDescription("Clear").assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithContentDescription("Stop").assertDoesNotExist()
        compose.onNodeWithText("Clear").assertDoesNotExist()
        compose.onNodeWithText("Stop").assertDoesNotExist()
    }

    @Test
    fun stopPreservesDraftAndClearRemovesHistoryAndDraft() {
        val controls = mutableListOf<String>()
        val state = mutableStateOf<ChatState>(ChatState.Responding(ChatConversationData(
            messages = listOf(ChatMessage(ChatRole.User, "Existing message")))))
        compose.setContent {
            ChatScreen(state.value, {}, onStop = {
                controls.add("stop")
                state.value = ChatState.Ready(state.value.data.copy(agentBusy = false))
                true
            }, onClear = {
                controls.add("clear")
                state.value = ChatState.Ready(state.value.data.copy(agentBusy = false, messages = emptyList()))
                true
            })
        }
        val editor = compose.onNode(hasSetTextAction())
        editor.performClick().performTextInput("Keep this draft until clear")
        compose.onNodeWithContentDescription("Clear").assertDoesNotExist()
        compose.onNodeWithContentDescription("Stop").assertIsEnabled().performClick()
        editor.assertTextEquals("Keep this draft until clear")
        compose.onNodeWithContentDescription("Stop").assertDoesNotExist()
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Existing message"))
        compose.onNodeWithText("Existing message").assertIsDisplayed()
        compose.onNodeWithContentDescription("Clear").assertIsEnabled().performClick()
        compose.onNodeWithText("Clear chat?").assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Clear chat?").assertDoesNotExist()
        editor.assertTextEquals("Keep this draft until clear")
        compose.onNodeWithText("Existing message").assertIsDisplayed()
        compose.onNodeWithContentDescription("Clear").assertIsEnabled().performClick()
        compose.onNodeWithText("Clear").performClick()
        editor.assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("")))
        compose.onNodeWithText("Existing message").assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf("stop", "clear"), controls) }
    }

    @Test
    fun steerIsAvailableOnlyWhileBusyAndSubmitsWithoutSending() {
        val steered = mutableListOf<String>()
        val sent = mutableListOf<String>()
        val state = mutableStateOf<ChatState>(ChatState.Ready())
        compose.setContent {
            ChatScreen(state.value, sent::add, onSteer = { steered.add(it.text); true })
        }
        compose.onNodeWithText("Steer").assertDoesNotExist()
        compose.runOnIdle { state.value = ChatState.Responding(state.value.data.copy(agentBusy = true)) }
        val steer = compose.onNodeWithText("Steer")
        steer.assertIsDisplayed().assertIsNotEnabled()
        val editor = compose.onNode(hasSetTextAction())
        editor.performClick().performTextInput("Use the public API")
        compose.onNodeWithContentDescription("Send").assertIsNotEnabled()
        steer.assertIsEnabled().performClick()
        editor.assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString(""))).assertIsFocused()
        compose.runOnIdle {
            assertEquals(listOf("Use the public API"), steered)
            assertEquals(emptyList<String>(), sent)
            state.value = ChatState.Ready(state.value.data.copy(agentBusy = false))
        }
        compose.onNodeWithText("Steer").assertDoesNotExist()
    }

    @Test
    fun anUnavailableChatShowsItsFailureAndAllowsReturningWithoutAComposer() {
        var returns = 0
        val components = TestComponents()
        compose.setContent {
            val model = viewModel<ChatViewModel> {
                fixtureChat(SavedStateHandle(), "/projects/missing", components.sessions,
                    actions = mockChatActions({}, null, {}),
                    chat = Result.Failure("The chat context is unavailable."),
                    dictation = Dictation(mockk<SpeechGateway> {
                        every { events } returns emptyFlow()
                        coEvery { isAvailable() } returns Result.Success(false)
                        coEvery { cancel() } returns Result.Success(Unit)
                    }, mockPermissions(), AppDispatchers()),
                    importAttachment = { Result.Failure("Images are unavailable.") })
            }
            UiChatScreen(onBack = { returns++ }, model = model)
        }
        compose.onNodeWithText("The chat context is unavailable.").assertIsDisplayed()
        compose.onAllNodes(hasSetTextAction()).assertCountEquals(0)
        compose.onNodeWithText("Back").performClick()
        compose.runOnIdle { assertEquals(1, returns) }
    }

    @Test
    fun keyboardSendSubmitsPromptAndClearsComposer() {
        val sent = mutableListOf<String>()
        compose.setContent { ChatScreen(ChatState.Ready(), sent::add) }
        val editor = compose.onNode(hasSetTextAction())
        editor.performTextInput("Hello")
        editor.performImeAction()
        compose.runOnIdle { assertEquals(listOf("Hello"), sent) }
        editor.assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("")))
        editor.performTextInput("   ")
        editor.performImeAction()
        compose.runOnIdle { assertEquals(listOf("Hello"), sent) }
    }

    @Test
    fun enterAndKeypadEnterEachSendOnce() {
        val sent = mutableListOf<String>()
        compose.setContent { ChatScreen(ChatState.Ready(), sent::add) }
        val editor = compose.onNode(hasSetTextAction())
        for (key in listOf(Key.Enter, Key.NumPadEnter)) {
            editor.performTextInput("Hello")
            editor.performKeyInput { pressKey(key) }
            editor.assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("")))
            editor.performKeyInput { pressKey(key) }
        }
        compose.runOnIdle { assertEquals(listOf("Hello", "Hello"), sent) }
    }

    @Test
    fun shiftEnterInsertsNewlineBeforeEnterSends() {
        val sent = mutableListOf<String>()
        compose.setContent { ChatScreen(ChatState.Ready(), sent::add) }
        val editor = compose.onNode(hasSetTextAction())
        editor.performTextInput("First")
        editor.performKeyInput {
            keyDown(Key.ShiftLeft)
            keyDown(Key.Enter)
            keyUp(Key.ShiftLeft)
            keyUp(Key.Enter)
        }
        editor.performTextInput("Second")
        editor.assertTextEquals("First\nSecond")
        compose.runOnIdle { assertEquals(emptyList<String>(), sent) }
        editor.performKeyInput { pressKey(Key.Enter) }
        compose.runOnIdle { assertEquals(listOf("First\nSecond"), sent) }
        editor.assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("")))
    }

    @Test
    fun sendIconIsBelowEditorAndPreservesSubmittedText() {
        val sent = mutableListOf<String>()
        compose.setContent { ChatScreen(ChatState.Ready(), sent::add) }
        val editor = compose.onNode(hasSetTextAction())
        val send = compose.onNodeWithContentDescription("Send")
        send.assertIsNotEnabled()
        val prompt = "  Review this\ncarefully  "
        editor.performTextInput(prompt)
        compose.runOnIdle {
            compose.runWithoutImplicitWait {
                val editorBounds = editor.fetchSemanticsNode().boundsInRoot
                val sendBounds = send.fetchSemanticsNode().boundsInRoot
                assertTrue("Send must be below the editor. Editor=$editorBounds, Send=$sendBounds", sendBounds.top >= editorBounds.bottom)
            }
        }
        send.performClick()
        compose.runOnIdle { assertEquals(listOf(prompt), sent) }
        editor.assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("")))
        send.assertIsNotEnabled()
    }

    @Test
    fun sendButtonKeepsComposerFocusedWhileResponding() {
        assertComposerStaysFocusedWhileResponding {
            compose.onNodeWithContentDescription("Send").performClick()
        }
    }

    @Test
    fun keyboardSendKeepsComposerFocusedWhileResponding() {
        assertComposerStaysFocusedWhileResponding { editor -> editor.performImeAction() }
    }

    @Test
    fun enterKeepsComposerFocusedWhileResponding() {
        assertComposerStaysFocusedWhileResponding { editor ->
            editor.performKeyInput { pressKey(Key.Enter) }
        }
    }

    private fun assertComposerStaysFocusedWhileResponding(send: (SemanticsNodeInteraction) -> Unit) {
        val sent = mutableListOf<String>()
        val state = mutableStateOf<ChatState>(ChatState.Ready())
        compose.setContent {
            ChatScreen(state.value, onSend = { prompt ->
                sent.add(prompt)
                state.value = ChatState.Responding(state.value.data)
            })
        }
        val editor = compose.onNode(hasSetTextAction())
        editor.performClick()
        editor.performTextInput("Hello")
        send(editor)
        compose.runOnIdle { assertEquals(listOf("Hello"), sent) }
        editor.assertIsFocused()
        editor.assertIsEnabled()
        editor.assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("")))
        editor.performTextInput("Next draft")
        send(editor)
        compose.runOnIdle { assertEquals(listOf("Hello"), sent) }
        editor.assertIsFocused()
        editor.assertTextEquals("Next draft")
        compose.runOnIdle { state.value = ChatState.Ready(state.value.data) }
        editor.assertIsFocused()
        editor.assertTextEquals("Next draft")
        send(editor)
        compose.runOnIdle { assertEquals(listOf("Hello", "Next draft"), sent) }
        editor.assertIsFocused()
        editor.assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("")))
    }

    @Test
    fun loadingSessionCanQueueADraftAndKeepsTheComposerFocused() {
        val sent = mutableListOf<String>()
        val state = mutableStateOf<ChatState>(ChatState.Starting())
        compose.setContent { ChatScreen(state.value, sent::add) }
        compose.onNodeWithText("Message").performClick()
        val editor = compose.onNode(hasSetTextAction())
        val send = compose.onNodeWithContentDescription("Send")
        editor.assertIsFocused()
        editor.performTextInput("Draft while loading")
        editor.assertTextEquals("Draft while loading")
        send.assertIsEnabled()
        editor.performImeAction()
        compose.runOnIdle { assertEquals(listOf("Draft while loading"), sent) }
        editor.assertIsFocused()
        editor.assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("")))
        editor.performTextInput("Next draft")
        compose.runOnIdle { state.value = ChatState.Ready(state.value.data) }
        editor.assertIsFocused()
        editor.assertTextEquals("Next draft")
        send.assertIsEnabled()
        send.performClick()
        compose.runOnIdle { assertEquals(listOf("Draft while loading", "Next draft"), sent) }
        editor.assertIsFocused()
        editor.assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("")))
    }

    @Test
    fun unavailableSessionKeepsDraftAndDisablesSubmission() {
        val sent = mutableListOf<String>()
        val state = mutableStateOf<ChatState>(ChatState.Ready())
        val sessionSuspended = mutableStateOf(false)
        compose.setContent { ChatScreen(state.value, sent::add, sessionSuspended = sessionSuspended.value) }
        val editor = compose.onNode(hasSetTextAction())
        val send = compose.onNodeWithContentDescription("Send")
        editor.performTextInput("Keep this draft")
        compose.runOnIdle { state.value = ChatState.Failed(message = "") }
        compose.onNodeWithText("Keep this draft").assertIsNotEnabled()
        send.assertIsNotEnabled()
        compose.runOnIdle { state.value = ChatState.Ready(); sessionSuspended.value = true }
        compose.onNodeWithText("Keep this draft").assertIsEnabled()
        send.assertIsNotEnabled()
        compose.runOnIdle { sessionSuspended.value = false }
        send.performClick()
        compose.runOnIdle { assertEquals(listOf("Keep this draft"), sent) }
    }
}
