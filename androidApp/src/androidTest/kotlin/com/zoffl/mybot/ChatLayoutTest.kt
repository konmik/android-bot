package com.zoffl.mybot

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import androidx.test.espresso.Espresso.closeSoftKeyboard
import com.zoffl.mybot.chat.ChatMessage
import com.zoffl.mybot.chat.ChatContent
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ChatRole
import com.zoffl.mybot.chat.ChatState
import com.zoffl.mybot.ui.chat.ChatScreen
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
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
        history.performScrollToNode(hasText("Message 0"))
        compose.onNodeWithText("Message 0").assertIsDisplayed()
        compose.onNodeWithContentDescription("Send").assertIsDisplayed()
        compose.onNodeWithText("You").assertDoesNotExist()
        compose.onNodeWithText("Assistant").assertDoesNotExist()
        history.performScrollToNode(hasText("Message 29"))
        editor.performClick()
        editor.performTextInput("First\nSecond\nThird\nFourth\nFifth")
        val withKeyboard = compose.onNodeWithText("Message 29").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue("The final message must stay above the composer with the keyboard open", withKeyboard.bottom < editor.fetchSemanticsNode().boundsInRoot.top)
        closeSoftKeyboard()
        compose.onNodeWithText("Message 29").assertIsDisplayed()
        val lastMessage = compose.onNodeWithText("Message 29").fetchSemanticsNode().boundsInRoot
        val input = editor.fetchSemanticsNode().boundsInRoot
        assertTrue("The final message must remain readable above the composer. Last=$lastMessage Input=$input", lastMessage.bottom < input.top)
        history.performScrollToNode(hasText("Message 0"))
        compose.onNodeWithText("Message 0").assertIsDisplayed()
        editor.assertIsDisplayed()
    }

    @Test
    fun longAssistantReplyOpensWithItsTailAboveComposer() {
        val reply = (1..80).joinToString("\n\n") { "Reply paragraph $it." } + "\n\nFinal reply paragraph."
        val messages = listOf(ChatMessage(ChatRole.User, "Explain this."), ChatMessage(ChatRole.Assistant, reply))
        compose.setContent { ChatScreen(ChatState(phase = ChatPhase.Ready, messages = messages), {}, projectName = "Project") }

        val tailNode = compose.onNodeWithText("Final reply paragraph.").assertIsDisplayed().fetchSemanticsNode()
        val tail = tailNode.boundsInRoot
        val input = compose.onNode(hasSetTextAction()).fetchSemanticsNode().boundsInRoot
        assertTrue("The reply tail must be fully visible above the composer. Tail=$tail Input=$input", tail.height >= tailNode.size.height - 1f && tail.bottom < input.top)
    }

    @Test
    fun streamingAssistantReplyKeepsItsGrowingTailAboveComposer() {
        val state = mutableStateOf(ChatState(phase = ChatPhase.Responding, messages = listOf(ChatMessage(ChatRole.Assistant, "Starting reply."))))
        compose.setContent { ChatScreen(state.value, {}, projectName = "Project") }
        compose.onNodeWithText("Starting reply.").assertIsDisplayed()

        for (paragraphs in listOf(40, 80)) {
            val marker = "Latest streamed paragraph $paragraphs."
            val reply = (1..paragraphs).joinToString("\n\n") { "Streamed paragraph $it." } + "\n\n$marker"
            compose.runOnIdle {
                state.value = state.value.copy(messages = listOf(ChatMessage(ChatRole.Assistant, reply)))
            }
            val tailNode = compose.onNodeWithText(marker).assertIsDisplayed().fetchSemanticsNode()
            val tail = tailNode.boundsInRoot
            val input = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.EditableText)).fetchSemanticsNode().boundsInRoot
            assertTrue("The streamed tail must stay visible above the composer. Tail=$tail Input=$input", tail.height >= tailNode.size.height - 1f && tail.bottom < input.top)
        }
    }

    @Test
    fun shortConversationStaysAtBottom() {
        val messages = listOf(ChatMessage(ChatRole.User, "Hello."), ChatMessage(ChatRole.Assistant, "Short reply."))
        compose.setContent { ChatScreen(ChatState(phase = ChatPhase.Ready, messages = messages), {}, projectName = "Project") }

        val reply = compose.onNodeWithText("Short reply.").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val input = compose.onNode(hasSetTextAction()).fetchSemanticsNode().boundsInRoot
        val maximumGap = with(compose.density) { 64.dp.toPx() }
        assertTrue("A short conversation must sit just above the composer. Reply=$reply Input=$input", input.top - reply.bottom in 0f..maximumGap)
    }

    @Test
    fun newRepliesStayAtBottom() {
        val state = mutableStateOf(ChatState(phase = ChatPhase.Ready, messages = List(30) { index ->
            ChatMessage(ChatRole.User, listOf(ChatContent.Text("Message $index")), id = "message-$index")
        }))
        compose.setContent { ChatScreen(state.value, {}) }
        compose.onNodeWithText("Message 29").assertIsDisplayed()
        for (index in 1..3) {
            compose.runOnIdle {
                state.value = state.value.copy(messages = state.value.messages + ChatMessage(
                    ChatRole.Assistant, listOf(ChatContent.Text("Reply $index")), id = "reply-$index",
                ))
            }
            val reply = compose.onNodeWithText("Reply $index").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val input = compose.onNode(hasSetTextAction()).fetchSemanticsNode().boundsInRoot
            assertTrue("New replies must stay above the composer", reply.bottom < input.top)
            val maximumGap = with(compose.density) { 64.dp.toPx() }
            assertTrue("New replies must remain at the bottom", input.top - reply.bottom < maximumGap)
        }
    }

    @Test
    fun olderPagesPreserveReadingPositionDuringLiveUpdates() {
        val messages = List(120) { index ->
            ChatMessage(ChatRole.User, listOf(ChatContent.Text("Message $index")), id = "message-$index")
        }
        val state = mutableStateOf(ChatState(
            phase = ChatPhase.Ready,
            messages = messages.takeLast(50),
            historyCursor = "message-70",
            hasOlderMessages = true,
        ))
        var requests = 0
        compose.setContent {
            ChatScreen(state.value, {}, onLoadOlder = {
                requests++
                state.value = state.value.copy(loadingHistory = true)
            })
        }
        compose.onNodeWithText("Message 119").assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, requests) }
        val history = compose.onNode(hasScrollToIndexAction())
        history.performScrollToNode(hasText("Message 70"))
        compose.waitUntil { requests == 1 }
        val before = compose.onNodeWithText("Message 70").fetchSemanticsNode().boundsInRoot
        compose.runOnIdle {
            state.value = state.value.copy(
                messages = messages.takeLast(100),
                historyCursor = "message-20",
                loadingHistory = false,
            )
        }
        val afterPage = compose.onNodeWithText("Message 70").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertEquals("Loading older messages must keep the same reading position", before.top, afterPage.top, 1f)
        compose.runOnIdle {
            assertEquals(1, requests)
            state.value = state.value.copy(messages = state.value.messages + ChatMessage(
                ChatRole.Assistant, listOf(ChatContent.Text("New response.")), id = "new-response",
            ))
        }
        val afterReply = compose.onNodeWithText("Message 70").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertEquals("New replies must not move someone reading history", afterPage.top, afterReply.top, 1f)
        history.performScrollToNode(hasText("Message 20"))
        compose.waitUntil { requests == 2 }
        compose.runOnIdle {
            state.value = state.value.copy(
                messages = messages,
                historyCursor = "message-0",
                hasOlderMessages = false,
                loadingHistory = false,
            )
        }
        history.performScrollToNode(hasText("Message 0"))
        compose.onNodeWithText("Message 0").assertIsDisplayed()
        compose.runOnIdle { assertEquals(2, requests) }
    }
}
