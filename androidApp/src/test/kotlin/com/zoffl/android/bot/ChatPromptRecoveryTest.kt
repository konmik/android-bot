package com.zoffl.android.bot

import android.app.Application
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.junit.rules.RuleChain
import com.zoffl.android.bot.stateful.chat.showIn
import com.zoffl.android.bot.stateful.chat.observe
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
import com.zoffl.android.bot.gateway.runtime.ChatPrompt
import com.zoffl.android.bot.gateway.runtime.ChatRole
import com.zoffl.android.bot.gateway.runtime.PiSessionEvent
import com.zoffl.android.bot.stateful.chat.ChatConversationData
import com.zoffl.android.bot.stateful.chat.ChatMessage
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.stateful.chat.conversationSubmission
import com.zoffl.android.bot.stateful.chat.ConversationSubmission
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h915dp-xxhdpi")
class ChatPromptRecoveryTest {
    private val compose = createComposeRule()
    @get:Rule val robolectricRules: RuleChain = robolectricComposeRules(compose)

    @Test
    fun rejectedPromptReturnsToTheComposerAndCanBeSubmittedAgain() {
        val state = mutableStateOf<ChatState>(ChatState.Ready(ChatConversationData(
            messages = listOf(ChatMessage(ChatRole.Assistant, "Earlier answer.")))))
        val rejected = MutableSharedFlow<ChatPrompt>(extraBufferCapacity = 1)
        val sent = mutableListOf<String>()
        lateinit var turn: ConversationSubmission
        compose.setContent {
            ChatTestScreen(state.value, { prompt ->
                sent.add(prompt)
                turn = conversationSubmission("request-${sent.size}", state.value, ChatPrompt(prompt, emptyList()))
                state.value = turn.showIn(state.value)
            }, rejectedPrompts = rejected)
        }
        val editor = compose.onNode(hasSetTextAction())
        editor.performTextInput("Try this question")
        compose.onNodeWithContentDescription("Send").performClick()
        editor.assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("")))
        compose.onNodeWithText("Try this question").assertIsDisplayed()
        compose.runOnIdle {
            val observed = turn.observe(state.value, PiSessionEvent.PromptReply(accepted = false, error = "The model rejected this request."))
            turn = observed.submission
            state.value = observed.chat
            if (observed.rejected) rejected.tryEmit(turn.prompt)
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
