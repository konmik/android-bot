package com.zoffl.mybot

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.text.AnnotatedString
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ChatState
import com.zoffl.mybot.ui.chat.PiChatScreen
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class ChatInputTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun keyboardSendSubmitsPromptAndClearsComposer() {
        val sent = mutableListOf<String>()
        compose.setContent { PiChatScreen(ChatState(phase = ChatPhase.Ready), sent::add) }
        val editor = compose.onNode(hasSetTextAction())
        editor.performTextInput("Hello Pi")
        editor.performImeAction()
        compose.runOnIdle { assertEquals(listOf("Hello Pi"), sent) }
        editor.assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("")))
        editor.performTextInput("   ")
        editor.performImeAction()
        compose.runOnIdle { assertEquals(listOf("Hello Pi"), sent) }
    }

    @Test
    fun enterAndKeypadEnterEachSendOnce() {
        val sent = mutableListOf<String>()
        compose.setContent { PiChatScreen(ChatState(phase = ChatPhase.Ready), sent::add) }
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
        compose.setContent { PiChatScreen(ChatState(phase = ChatPhase.Ready), sent::add) }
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
}
