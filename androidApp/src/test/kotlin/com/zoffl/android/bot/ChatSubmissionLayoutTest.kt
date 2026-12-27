package com.zoffl.android.bot

import android.app.Application
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.unit.dp
import com.zoffl.android.bot.ChatTestScreen as ChatScreen
import com.zoffl.android.bot.gateway.runtime.ChatContent
import com.zoffl.android.bot.gateway.runtime.ChatMessage
import com.zoffl.android.bot.gateway.runtime.ChatRole
import com.zoffl.android.bot.stateful.chat.ChatConversationData
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.stateful.chat.data
import com.zoffl.android.bot.stateful.chat.withData
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h915dp-xxhdpi")
class ChatSubmissionLayoutTest {
    private val compose = createComposeRule()
    @get:Rule val robolectricRules: RuleChain = robolectricComposeRules(compose)

    @Test
    fun sendingFirstMessageStartsAtTop() {
        val state = mutableStateOf<ChatState>(ChatState.Ready())
        compose.setContent {
            ChatScreen(state.value, { text ->
                state.value = ChatState.Responding(state.value.data.copy(messages = listOf(
                    ChatMessage(ChatRole.User, listOf(ChatContent.Text(text)), id = "first-user"),
                )))
            })
        }
        compose.onNode(hasSetTextAction()).performTextInput("First question.")
        compose.onNodeWithContentDescription("Send").performClick()
        compose.waitForIdle()
        val user = compose.onNodeWithText("First question.").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        compose.assertFirstMessageAtTop("First question.")
        compose.runOnIdle {
            state.value = state.value.withData(state.value.data.copy(messages = listOf(
                ChatMessage(ChatRole.User, listOf(ChatContent.Text("First question.")), id = "native-user"),
                ChatMessage(ChatRole.Assistant, listOf(ChatContent.Text("A reply.")), id = "native-answer"),
            )))
        }
        val saved = compose.onNodeWithText("First question.").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertEquals("Saving the submitted message must preserve its position", user.top, saved.top, 1f)
    }

    @Test
    fun firstSubmittedMessageStaysAtTopWhenViewportShrinksDuringPlacement() {
        assertFirstMessagePlacementAfterResize(saveDuringPlacement = false)
    }

    @Test
    fun savedFirstMessageStaysAtTopWhenViewportShrinksDuringPlacement() {
        assertFirstMessagePlacementAfterResize(saveDuringPlacement = true)
    }

    private fun assertFirstMessagePlacementAfterResize(saveDuringPlacement: Boolean) {
        val state = mutableStateOf<ChatState>(ChatState.Ready())
        val height = mutableStateOf(600.dp)
        val savedMessages = listOf(
            ChatMessage(ChatRole.User, listOf(ChatContent.Text("First question.")), id = "native-user"),
            ChatMessage(ChatRole.Assistant, listOf(ChatContent.Text("A reply.")), id = "native-answer"),
        )
        compose.setContent {
            Box(Modifier.fillMaxWidth().height(height.value)) {
                ChatScreen(state.value, { text ->
                    state.value = ChatState.Responding(state.value.data.copy(messages = listOf(
                        ChatMessage(ChatRole.User, listOf(ChatContent.Text(text)), id = "first-user"),
                    )))
                })
            }
        }
        compose.onNode(hasSetTextAction()).performTextInput("First question.")
        compose.waitForIdle()
        compose.mainClock.autoAdvance = false
        try {
            compose.onNodeWithContentDescription("Send").performClick()
            repeat(2) { compose.mainClock.advanceTimeByFrame() }
            compose.runOnUiThread {
                height.value = 400.dp
                if (saveDuringPlacement) state.value = state.value.withData(state.value.data.copy(messages = savedMessages))
            }
            repeat(90) { compose.mainClock.advanceTimeByFrame() }
            val user = compose.onNodeWithText("First question.").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            compose.assertFirstMessageAtTop("First question.")
            compose.runOnUiThread { state.value = state.value.withData(state.value.data.copy(messages = savedMessages)) }
            repeat(8) { frame ->
                compose.mainClock.advanceTimeByFrame()
                val saved = compose.onNodeWithText("First question.").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                assertEquals("Saving the submitted message must preserve its resized position on frame $frame", user.top, saved.top, 1f)
            }
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun submittedBubbleBottomFollowsKeyboardAndGrowingComposer() {
        val state = mutableStateOf<ChatState>(ChatState.Ready(ChatConversationData(messages = List(30) { index ->
            ChatMessage(ChatRole.User, listOf(ChatContent.Text("Message $index")), id = "message-$index")
        })))
        val prompt = "First line\nSecond line\nThird line\nFourth line\nFifth line"
        compose.setContent {
            ChatScreen(state.value, { text ->
                state.value = ChatState.Responding(state.value.data.copy(messages = state.value.data.messages +
                    ChatMessage(ChatRole.User, listOf(ChatContent.Text(text)), id = "submitted-user")))
            })
        }
        val editor = compose.onNode(hasSetTextAction())
        editor.performClick()
        editor.performTextInput(prompt)
        compose.onNodeWithContentDescription("Send").performClick()
        compose.waitForIdle()
        compose.assertMessageBottomAtCenter(prompt)
        compose.waitForIdle()
        compose.assertMessageBottomAtCenter(prompt)
        editor.performClick()
        editor.performTextInput("Draft line one\nDraft line two\nDraft line three\nDraft line four\nDraft line five")
        compose.waitForIdle()
        compose.assertMessageBottomAtCenter(prompt)
        compose.waitForIdle()
        compose.assertMessageBottomAtCenter(prompt)
    }

    @Test
    fun submittedBubbleBottomFollowsViewportResizeAfterPlacementSettles() {
        val state = mutableStateOf<ChatState>(ChatState.Ready(ChatConversationData(messages = List(3) { index ->
            ChatMessage(ChatRole.User, listOf(ChatContent.Text("Message $index")), id = "message-$index")
        }, hasOlderMessages = true, loadingHistory = true)))
        val height = mutableStateOf(600.dp)
        val prompt = "A question with\nmore than one line."
        compose.setContent {
            Box(Modifier.fillMaxWidth().height(height.value)) {
                ChatScreen(state.value, { text ->
                    state.value = ChatState.Responding(state.value.data.copy(messages = state.value.data.messages +
                        ChatMessage(ChatRole.User, listOf(ChatContent.Text(text)), id = "submitted-user")))
                })
            }
        }
        compose.onNode(hasSetTextAction()).performTextInput(prompt)
        compose.onNodeWithContentDescription("Send").performClick()
        compose.waitForIdle()
        compose.assertMessageBottomAtCenter(prompt)
        compose.runOnIdle { height.value = 400.dp }
        compose.waitForIdle()
        compose.assertMessageBottomAtCenter(prompt)
        compose.runOnIdle { height.value = 600.dp }
        compose.waitForIdle()
        compose.assertMessageBottomAtCenter(prompt)
    }

    @Test
    fun draggingDuringSubmissionPreservesReadingPositionAfterViewportResize() {
        val state = mutableStateOf<ChatState>(ChatState.Ready(ChatConversationData(messages = List(30) { index ->
            ChatMessage(ChatRole.User, listOf(ChatContent.Text("Message $index")), id = "message-$index")
        })))
        val height = mutableStateOf(600.dp)
        compose.setContent {
            Box(Modifier.fillMaxWidth().height(height.value)) {
                ChatScreen(state.value, { text ->
                    state.value = ChatState.Responding(state.value.data.copy(messages = state.value.data.messages +
                        ChatMessage(ChatRole.User, listOf(ChatContent.Text(text)), id = "submitted-user")))
                })
            }
        }
        compose.onNode(hasSetTextAction()).performTextInput("New question.")
        compose.waitForIdle()
        val initialTail = compose.onNodeWithText("Message 29").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val minimumMovement = with(compose.density) { 4.dp.toPx() }
        compose.mainClock.autoAdvance = false
        try {
            compose.onNodeWithContentDescription("Send").performClick()
            compose.waitUntil(10_000) {
                compose.mainClock.advanceTimeByFrame()
                compose.onAllNodesWithText("Message 29").fetchSemanticsNodes().any {
                    abs(it.boundsInRoot.top - initialTail.top) > minimumMovement
                }
            }
            compose.onNode(hasScrollToIndexAction()).performTouchInput { swipeDown() }
            repeat(90) {
                compose.mainClock.advanceTimeByFrame()
                compose.onAllNodesWithText("New question.").fetchSemanticsNodes()
            }
            val header = compose.onNodeWithContentDescription("Back").fetchSemanticsNode().boundsInRoot
            val editor = compose.onNode(hasSetTextAction()).fetchSemanticsNode().boundsInRoot
            val reading = (0 until 30).firstNotNullOf { index ->
                compose.onAllNodesWithText("Message $index").fetchSemanticsNodes().firstOrNull { node ->
                    node.boundsInRoot.top > header.bottom && node.boundsInRoot.bottom < editor.top &&
                        node.boundsInRoot.height >= node.size.height - 1f
                }?.let { "Message $index" to it.boundsInRoot }
            }
            compose.runOnUiThread { height.value = 400.dp }
            repeat(90) { frame ->
                compose.mainClock.advanceTimeByFrame()
                val visible = compose.onNodeWithText(reading.first).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                assertEquals("A viewport resize must preserve the history selected by the user on frame $frame",
                    reading.second.top, visible.top, 1f)
            }
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun sendingScrollsSmoothlyToTheNewTurnAndThenStaysStill() {
        assertSendingScrollsSmoothly(30)
    }

    @Test
    fun sendingFromShortHistoryScrollsSmoothly() {
        assertSendingScrollsSmoothly(3)
    }

    @Test
    fun firstMessageStartsAtTopAndLaterMessagesEndAtCenter() {
        val state = mutableStateOf<ChatState>(ChatState.Ready())
        compose.setContent {
            ChatScreen(state.value, { prompt ->
                state.value = ChatState.Responding(state.value.data.copy(messages = state.value.data.messages +
                    ChatMessage(ChatRole.User, listOf(ChatContent.Text(prompt)), id = "message-${state.value.data.messages.size}")))
            })
        }
        var previous: String? = null
        for (prompt in listOf("First message.", "Second message.", "Third message.")) {
            compose.runOnIdle { state.value = ChatState.Ready(state.value.data) }
            compose.onNode(hasSetTextAction()).performTextInput(prompt)
            compose.onNodeWithContentDescription("Send").performClick()
            if (previous == null) compose.assertFirstMessageAtTop(prompt) else compose.assertMessageBottomAtCenter(prompt)
            previous?.let { compose.onNodeWithText(it).assertIsDisplayed() }
            previous = prompt
        }
    }

    @Test
    fun sendingMultilineMessageScrollsSmoothly() {
        assertSendingScrollsSmoothly(30, "First line\nSecond line\nThird line\nFourth line\nFifth line")
    }

    @Test
    fun sendingWhileOlderHistoryLoadsScrollsSmoothly() {
        assertSendingScrollsSmoothly(3, prependHistory = true)
    }

    private fun assertSendingScrollsSmoothly(messageCount: Int, prompt: String = "Continue.", prependHistory: Boolean = false) {
        val state = mutableStateOf<ChatState>(ChatState.Ready(ChatConversationData(hasOlderMessages = prependHistory, loadingHistory = prependHistory, messages = List(messageCount) { index ->
            ChatMessage(ChatRole.User, listOf(ChatContent.Text("Message $index")), id = "message-$index")
        })))
        compose.setContent {
            ChatScreen(state.value, { prompt ->
                state.value = ChatState.Responding(state.value.data.copy(
                    messages = state.value.data.messages + ChatMessage(ChatRole.User, listOf(ChatContent.Text(prompt)), id = "next-user-message"),
                ))
            })
        }
        compose.onNode(hasSetTextAction()).performTextInput(prompt)
        compose.waitForIdle()
        val tailText = "Message ${messageCount - 1}"
        val initialTail = compose.tailAboveComposer(tailText)

        compose.mainClock.autoAdvance = false
        try {
            compose.onNodeWithContentDescription("Send").performClick()
            compose.mainClock.advanceTimeByFrame()
            val firstTail = compose.onAllNodesWithText(tailText).fetchSemanticsNodes()
                .firstOrNull { it.boundsInRoot.height > 0f }?.boundsInRoot
            val maximumFirstFrameMovement = with(compose.density) { 32.dp.toPx() }
            assertTrue("Sending must preserve the visible history before the animation moves it", firstTail != null &&
                abs(firstTail.top - initialTail.top) <= maximumFirstFrameMovement)
            val frames = List(90) { frame ->
                if (prependHistory && frame == 8) {
                    compose.runOnUiThread {
                        state.value = state.value.withData(state.value.data.copy(hasOlderMessages = false, loadingHistory = false, messages = List(10) { index ->
                            ChatMessage(ChatRole.User, listOf(ChatContent.Text("Older message $index")), id = "older-message-$index")
                        } + state.value.data.messages))
                    }
                }
                compose.mainClock.advanceTimeByFrame()
                compose.onAllNodesWithText(prompt).fetchSemanticsNodes()
                    .firstOrNull { it.boundsInRoot.height > 0f }?.boundsInRoot
            }
            val user = compose.onNodeWithText(prompt).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val intermediateTops = frames.mapNotNull { it?.top }.filter { it > user.top + 1f }
            assertTrue("The submitted message must visibly travel toward the middle", intermediateTops.any { first ->
                intermediateTops.any { second -> abs(first - second) > 1f }
            })
            compose.assertMessageBottomAtCenter(prompt)
            compose.onNodeWithText(tailText).assertIsDisplayed()
            repeat(8) { frame ->
                compose.mainClock.advanceTimeByFrame()
                assertEquals("The new message must stay still after scrolling finishes on frame $frame", user,
                    compose.onNodeWithText(prompt).assertIsDisplayed().fetchSemanticsNode().boundsInRoot,
                )
            }
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun submittedTurnReservesReplySpaceAndStaysStillWhileStreaming() {
        val state = mutableStateOf<ChatState>(ChatState.Ready(ChatConversationData(messages = List(30) { index ->
            ChatMessage(ChatRole.User, listOf(ChatContent.Text("Message $index")), id = "message-$index")
        })))
        compose.setContent { ChatScreen(state.value, {}) }
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Message 0"))
        val user = ChatMessage(ChatRole.User, listOf(ChatContent.Text("Explain the next step.")), id = "new-turn")
        val marker = "Start reading this reply"
        val bot = ChatMessage(ChatRole.Assistant, listOf(ChatContent.Text("$marker 00.")), id = "new-answer")
        compose.runOnIdle { state.value = ChatState.Responding(state.value.data.copy(messages = state.value.data.messages + user)) }
        val userBounds = compose.onNodeWithText("Explain the next step.").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        compose.assertMessageBottomAtCenter("Explain the next step.")
        compose.onNodeWithText("Message 29").assertIsDisplayed()
        compose.runOnIdle { state.value = state.value.withData(state.value.data.copy(messages = state.value.data.messages + bot)) }
        val reading = compose.onNodeWithText(marker, substring = true)
        compose.waitUntil(10_000) { compose.onAllNodesWithText(marker, substring = true).fetchSemanticsNodes().any { it.boundsInRoot.height > 0f } }
        val replyBounds = reading.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val input = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.EditableText)).fetchSemanticsNode().boundsInRoot
        assertTrue("The first reply paragraph must fit above the composer", replyBounds.bottom < input.top)
        compose.mainClock.autoAdvance = false
        try {
            for (count in listOf(3, 80)) {
                val updatedMarker = "$marker ${count.toString().padStart(2, '0')}."
                val text = updatedMarker + "\n\n" + (1..count).joinToString("\n\n") { "More reply content $it." }
                compose.runOnUiThread { state.value = state.value.withData(state.value.data.copy(messages = state.value.data.messages.dropLast(1) + bot.copy(content = listOf(ChatContent.Text(text))))) }
                compose.waitUntil(10_000) {
                    compose.mainClock.advanceTimeByFrame()
                    assertEquals("Streaming must preserve the submitted user message", userBounds,
                        compose.onNodeWithText("Explain the next step.").assertIsDisplayed().fetchSemanticsNode().boundsInRoot)
                    assertEquals("Streaming must preserve the beginning of the answer", replyBounds,
                        reading.assertIsDisplayed().fetchSemanticsNode().boundsInRoot)
                    compose.onAllNodesWithText(updatedMarker).fetchSemanticsNodes().isNotEmpty()
                }
            }
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.runOnIdle { state.value = ChatState.Ready(state.value.data.copy(completedAssistantMessage = bot.completion())) }
        compose.tailAboveComposer("More reply content 80.")
    }
}
