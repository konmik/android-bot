package com.zoffl.android.bot

import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.zoffl.android.bot.gateway.runtime.ChatMessage
import com.zoffl.android.bot.gateway.runtime.ChatRole
import com.zoffl.android.bot.stateful.chat.ChatConversationData
import com.zoffl.android.bot.stateful.chat.ChatMessage
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.ChatTestScreen as ChatScreen
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class ChatOpeningTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun existingAssistantMessageIsVisibleOnTheFirstFrameAndStaysVisibleWhenReopened() {
        val messages = listOf(
            ChatMessage(ChatRole.User, "Check my calendar."),
            ChatMessage(ChatRole.Assistant, "There is a meeting conflict."),
            ChatMessage(ChatRole.User, "Which meetings conflict?"),
        )
        assertMessagesAppearWithoutBlinking(messages, listOf(
            "Check my calendar.", "There is a meeting conflict.", "Which meetings conflict?",
        ))
    }

    @Test
    fun latestAssistantMessageIsVisibleOnTheFirstFrameAndStaysVisibleWhenReopened() {
        val messages = listOf(
            ChatMessage(ChatRole.User, "Check my calendar."),
            ChatMessage(ChatRole.Assistant, "There is a meeting conflict."),
        )
        assertMessagesAppearWithoutBlinking(messages, listOf("Check my calendar.", "There is a meeting conflict."))
    }

    private fun assertMessagesAppearWithoutBlinking(messages: List<ChatMessage>, visibleText: List<String>) {
        val showChat = mutableStateOf(false)
        compose.setContent {
            val holder = rememberSaveableStateHolder()
            if (showChat.value) {
                holder.SaveableStateProvider("calendar") {
                    ChatScreen(
                        ChatState.Ready(ChatConversationData(cwd = "/projects/calendar", messages = messages)),
                        {}, onBack = { showChat.value = false }, projectName = "Calendar Confirmer",
                    )
                }
            } else {
                Button(onClick = { showChat.value = true }) { Text("Open chat") }
            }
        }
        compose.mainClock.autoAdvance = false
        try {
            repeat(2) { opening ->
                compose.onNodeWithText("Open chat").performClick()
                compose.mainClock.advanceTimeByFrame()
                val firstFrame = visibleText.associateWith { text ->
                    compose.onNodeWithText(text).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                }
                val editor = compose.onNode(hasSetTextAction()).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                repeat(12) { frame ->
                    compose.mainClock.advanceTimeByFrame()
                    firstFrame.forEach { (text, initial) ->
                        val current = compose.onNodeWithText(text).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                        assertBoundsUnchanged("Opening $opening frame $frame message $text", initial, current)
                    }
                    val currentEditor = compose.onNode(hasSetTextAction()).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                    assertBoundsUnchanged("Opening $opening frame $frame composer", editor, currentEditor)
                }
                compose.onNodeWithContentDescription("Back").performClick()
                compose.mainClock.advanceTimeByFrame()
            }
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    private fun assertBoundsUnchanged(message: String, initial: Rect, current: Rect) {
        assertEquals("$message top", initial.top, current.top, 1f)
        assertEquals("$message bottom", initial.bottom, current.bottom, 1f)
    }
}
