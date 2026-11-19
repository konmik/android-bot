package com.zoffl.mybot

import com.zoffl.mybot.stateful.chat.showIn
import com.zoffl.mybot.stateful.chat.observe
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.zoffl.mybot.stateful.chat.ChatMessage
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatPrompt
import com.zoffl.mybot.stateful.chat.ChatRole
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.stateful.chat.conversationSubmission
import com.zoffl.mybot.stateful.chat.ConversationSubmission
import com.zoffl.mybot.gateway.runtime.SessionEvent
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class ChatPromptRecoveryTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun rejectedPromptReturnsToTheComposerAndCanBeSubmittedAgain() {
        val state = mutableStateOf(ChatState(phase = ChatPhase.Ready,
            messages = listOf(ChatMessage(ChatRole.Assistant, "Earlier answer."))))
        val sent = mutableListOf<String>()
        lateinit var turn: ConversationSubmission
        compose.setContent {
            ChatTestScreen(state.value, { prompt ->
                sent.add(prompt)
                turn = conversationSubmission("request-${sent.size}", state.value, ChatPrompt(prompt, emptyList()))
                state.value = turn.showIn(state.value)
            })
        }
        val editor = compose.onNode(hasSetTextAction())
        editor.performTextInput("Try this question")
        compose.onNodeWithContentDescription("Send").performClick()
        editor.assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("")))
        compose.onNodeWithText("Try this question").assertIsDisplayed()
        compose.runOnIdle {
            state.value = turn.observe(state.value, SessionEvent(id = "request-1", type = "response",
                command = "prompt", success = false, error = "The model rejected this request.")).also { turn = it.submission }.chat
        }
        editor.assertTextEquals("Try this question")
        editor.assert(SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, TextRange("Try this question".length)))
        compose.onNodeWithText("The model rejected this request.").assertIsDisplayed()
        compose.onNodeWithText("Earlier answer.").assertIsDisplayed()
        compose.onNodeWithContentDescription("Send").assertIsEnabled().performClick()
        editor.assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("")))
        compose.onNodeWithText("Try this question").assertIsDisplayed()
        compose.runOnIdle { assertEquals(listOf("Try this question", "Try this question"), sent) }
    }
}
