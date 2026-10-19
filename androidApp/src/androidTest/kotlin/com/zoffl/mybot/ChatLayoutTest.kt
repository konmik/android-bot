package com.zoffl.mybot

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.test.espresso.Espresso.closeSoftKeyboard
import com.zoffl.mybot.chat.ChatMessage
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ChatRole
import com.zoffl.mybot.chat.ChatState
import com.zoffl.mybot.ui.chat.ChatScreen
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ChatLayoutTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun historyScrollsAndFinalMessageStaysAboveGrowingComposer() {
        val messages = List(30) { index ->
            ChatMessage(if (index % 2 == 0) ChatRole.User else ChatRole.Assistant, "Message $index")
        }
        compose.setContent { ChatScreen(ChatState(phase = ChatPhase.Ready, messages = messages), {}, projectName = "Project") }
        val history = compose.onNode(hasScrollToIndexAction())
        val editor = compose.onNode(hasSetTextAction())
        val initialLastMessage = compose.onNodeWithText("Message 29").fetchSemanticsNode().boundsInRoot
        assertTrue("The latest message must start above the composer", initialLastMessage.bottom < editor.fetchSemanticsNode().boundsInRoot.top)
        history.performScrollToIndex(0)
        compose.onNodeWithText("Message 0").assertIsDisplayed()
        compose.onNodeWithContentDescription("Send").assertIsDisplayed()
        compose.onNodeWithText("You").assertDoesNotExist()
        compose.onNodeWithText("Assistant").assertDoesNotExist()
        editor.performTextInput("First\nSecond\nThird\nFourth\nFifth")
        closeSoftKeyboard()
        history.performScrollToIndex(messages.lastIndex)
        history.performTouchInput { swipeUp() }
        compose.onNodeWithText("Message 29").assertIsDisplayed()
        val lastMessage = compose.onNodeWithText("Message 29").fetchSemanticsNode().boundsInRoot
        val input = editor.fetchSemanticsNode().boundsInRoot
        assertTrue("The final message must remain readable above the composer. Last=$lastMessage Input=$input", lastMessage.bottom < input.top)
        history.performScrollToIndex(0)
        compose.onNodeWithText("Message 0").assertIsDisplayed()
        editor.assertIsDisplayed()
    }
}
