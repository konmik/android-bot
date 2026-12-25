package com.zoffl.android.bot

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import com.zoffl.android.bot.ChatTestScreen as ChatScreen
import com.zoffl.android.bot.gateway.runtime.ChatContent
import com.zoffl.android.bot.gateway.runtime.ChatMessage
import com.zoffl.android.bot.gateway.runtime.ChatRole
import com.zoffl.android.bot.gateway.runtime.CompletedAssistantMessage
import com.zoffl.android.bot.stateful.chat.ChatConversationData
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.stateful.chat.data
import com.zoffl.android.bot.stateful.chat.withData
import com.zoffl.android.bot.ui.chat.ChatContentState
import com.zoffl.android.bot.ui.chat.ChatConversationLayout
import com.zoffl.android.bot.ui.chat.ChatHistoryState
import com.zoffl.android.bot.ui.chat.chatTimeline
import com.zoffl.android.bot.util.Result
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ChatReplyAndHistoryLayoutTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun completedReplyThatFitsIsFullyVisibleAboveTheComposer() {
        val head = "The complete answer starts here."
        val partialTail = "The streamed answer ends here for now."
        val tail = "The complete answer ends here."
        val paragraphs = listOf(head) + (1..4).map { "Answer paragraph $it." }
        val completion = CompletedAssistantMessage("entry:answer:0", "generation:answer:0:1")
        val answer = ChatMessage(ChatRole.Assistant,
            listOf(ChatContent.Text((paragraphs + partialTail).joinToString("\n\n"))), id = completion.messageId)
        val finished = answer.copy(content = listOf(ChatContent.Text((paragraphs + tail).joinToString("\n\n"))))
        val earlier = ChatMessage(ChatRole.User, listOf(ChatContent.Text("Earlier question.")), id = "earlier")
        val question = ChatMessage(ChatRole.User, listOf(ChatContent.Text("Explain this answer.")), id = "question")
        val state = mutableStateOf<ChatState>(ChatState.Ready(ChatConversationData(messages = listOf(earlier))))
        compose.setContent {
            Box(Modifier.fillMaxWidth().height(480.dp)) { ChatScreen(state.value, {}) }
        }
        compose.runOnIdle {
            state.value = ChatState.Responding(state.value.data.copy(messages = listOf(earlier, question)))
        }
        compose.assertMessageBottomAtCenter("Explain this answer.")
        compose.runOnIdle { state.value = state.value.withData(state.value.data.copy(messages = state.value.data.messages + answer)) }
        compose.onNodeWithText(head).assertIsDisplayed()
        val area = compose.chatAreaBounds()
        val unfinishedTail = compose.onNodeWithText(partialTail).fetchSemanticsNode().boundsInRoot
        assertTrue("The reply must start partly under the composer. Reply=$unfinishedTail Chat=$area", unfinishedTail.bottom > area.bottom)

        compose.runOnIdle {
            state.value = state.value.withData(state.value.data.copy(messages = listOf(earlier, question, finished), completedAssistantMessage = completion))
        }
        compose.waitUntil(10_000) { compose.onAllNodesWithText(tail).fetchSemanticsNodes().isNotEmpty() }
        val finalHead = compose.onNodeWithText(head).assertIsDisplayed().fetchSemanticsNode()
        val finalTail = compose.onNodeWithText(tail).assertIsDisplayed().fetchSemanticsNode()
        assertTrue("The full reply must clear the top bar. Reply=${finalHead.boundsInRoot} Chat=$area",
            finalHead.boundsInRoot.top >= area.top && finalHead.boundsInRoot.height >= finalHead.size.height - 1f)
        assertTrue("The full reply must clear the composer. Reply=${finalTail.boundsInRoot} Chat=$area",
            finalTail.boundsInRoot.bottom <= area.bottom && finalTail.boundsInRoot.height >= finalTail.size.height - 1f)

        compose.runOnIdle { state.value = state.value.withData(state.value.data.copy(agentBusy = true)) }
        assertEquals(finalHead.boundsInRoot, compose.onNodeWithText(head).fetchSemanticsNode().boundsInRoot)
        assertEquals(finalTail.boundsInRoot, compose.onNodeWithText(tail).fetchSemanticsNode().boundsInRoot)

        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(1)
        val beforeRestart = compose.onNodeWithText(head).fetchSemanticsNode().boundsInRoot
        assertTrue(compose.onNodeWithText(tail).fetchSemanticsNode().boundsInRoot.bottom > area.bottom)
        compose.runOnIdle {
            val reloaded = completion.copy(messageId = completion.durableId)
            state.value = state.value.withData(state.value.data.copy(messages = listOf(earlier, question, finished.copy(id = reloaded.messageId)),
                completedAssistantMessage = reloaded))
        }
        assertEquals(beforeRestart, compose.onNodeWithText(head).fetchSemanticsNode().boundsInRoot)
    }

    @Test
    fun receivingACompletedReplyKeepsEarlierHistoryInPlace() {
        val past = List(20) { index ->
            ChatMessage(ChatRole.User, listOf(ChatContent.Text("Earlier message $index.")), id = "past-$index")
        }
        val question = ChatMessage(ChatRole.User, listOf(ChatContent.Text("New question.")), id = "question")
        val reply = ChatMessage(ChatRole.Assistant, listOf(ChatContent.Text("New answer.")), id = "answer")
        val state = mutableStateOf<ChatState>(ChatState.Ready(ChatConversationData(messages = past)))
        compose.setContent { Box(Modifier.fillMaxWidth().height(480.dp)) { ChatScreen(state.value, {}) } }
        compose.runOnIdle {
            state.value = ChatState.Responding(state.value.data.copy(messages = past + question + reply))
        }
        compose.onNodeWithText("New question.").assertIsDisplayed()
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(0)
        val earlier = compose.onNodeWithText("Earlier message 0.").assertIsDisplayed()
        val before = earlier.fetchSemanticsNode().boundsInRoot
        compose.runOnIdle { state.value = state.value.withData(state.value.data.copy(completedAssistantMessage = reply.completion())) }
        assertEquals(before, earlier.assertIsDisplayed().fetchSemanticsNode().boundsInRoot)
    }

    @Test
    fun completingTheReplyBeingReadRevealsItsTailAfterADrag() {
        val tail = "Final reply line."
        val text = (1..80).joinToString("\n\n") { "Reply paragraph $it." } + "\n\n$tail"
        val reply = ChatMessage(ChatRole.Assistant, listOf(ChatContent.Text(text)), id = "generation:reply:0:1")
        val state = mutableStateOf<ChatState>(ChatState.Responding(ChatConversationData(messages = listOf(reply))))
        compose.setContent { ChatScreen(state.value, {}) }
        compose.tailAboveComposer(tail)

        compose.onNode(hasScrollToIndexAction()).performTouchInput { swipeDown() }
        val area = compose.chatAreaBounds()
        assertTrue("Dragging within the reply must move its tail out of view",
            compose.onAllNodesWithText(tail).fetchSemanticsNodes().none { it.boundsInRoot.bottom in area.top..area.bottom })

        compose.runOnIdle { state.value = state.value.withData(state.value.data.copy(completedAssistantMessage = reply.completion())) }
        compose.tailAboveComposer(tail)
    }

    @Test
    fun streamingAssistantReplyStaysStillUntilCompletionShowsItsTail() {
        val marker = "Reading this paragraph"
        val paragraphs = (1..80).joinToString("\n\n") { "Streamed paragraph $it." }
        val message = ChatMessage(ChatRole.Assistant, listOf(ChatContent.Text("$paragraphs\n\n$marker 80.")), id = "streaming-reply")
        val state = mutableStateOf<ChatState>(ChatState.Responding(ChatConversationData(messages = listOf(message))))
        compose.setContent { ChatScreen(state.value, {}, projectName = "Project") }
        val reading = compose.onNodeWithText(marker, substring = true)
        compose.waitUntil(10_000) { compose.onAllNodesWithText(marker, substring = true).fetchSemanticsNodes().any { it.boundsInRoot.height > 0f } }
        val initialBounds = reading.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        compose.mainClock.autoAdvance = false
        try {
            for (count in listOf(90, 99)) {
                val updatedMarker = "$marker $count."
                val reply = "$paragraphs\n\n$updatedMarker\n\n" +
                    (81..count).joinToString("\n\n") { "Streamed paragraph $it." } +
                    "\n\nLatest streamed paragraph $count."
                compose.runOnUiThread {
                    state.value = state.value.withData(state.value.data.copy(messages = listOf(message.copy(content = listOf(ChatContent.Text(reply))))))
                }
                compose.waitUntil(10_000) {
                    compose.mainClock.advanceTimeByFrame()
                    assertEquals("Streaming must not move the paragraph being read", initialBounds,
                        reading.assertIsDisplayed().fetchSemanticsNode().boundsInRoot)
                    compose.onAllNodesWithText(updatedMarker).fetchSemanticsNodes().isNotEmpty()
                }
                repeat(8) { frame ->
                    compose.mainClock.advanceTimeByFrame()
                    assertEquals("Streaming must preserve the reading position on frame $frame", initialBounds,
                        reading.assertIsDisplayed().fetchSemanticsNode().boundsInRoot)
                }
            }
            compose.runOnUiThread { state.value = ChatState.Ready(state.value.data.copy(completedAssistantMessage = message.completion())) }
            val intermediatePositions = buildSet {
                repeat(40) {
                    compose.mainClock.advanceTimeByFrame()
                    val bounds = compose.onAllNodesWithText(marker, substring = true).fetchSemanticsNodes()
                        .firstOrNull { it.boundsInRoot.height > 0f }?.boundsInRoot
                    if (bounds != null && bounds.top < initialBounds.top - 1f) add(bounds.top)
                }
            }
            assertTrue("Completion must move the reply over multiple frames", intermediatePositions.size > 1)
        } finally {
            compose.mainClock.autoAdvance = true
        }
        val tail = compose.tailAboveComposer("Latest streamed paragraph 99.")
        compose.runOnIdle { state.value = state.value.withData(state.value.data.copy(agentBusy = true)) }
        assertEquals(tail, compose.tailAboveComposer("Latest streamed paragraph 99."))
    }

    @Test
    fun aShortStreamedReplyStaysStillAsItBecomesLongThenRevealsItsTail() {
        val marker = "Read the beginning here"
        val message = ChatMessage(ChatRole.Assistant, listOf(ChatContent.Text("$marker 00.")), id = "short-stream")
        val state = mutableStateOf<ChatState>(ChatState.Responding(ChatConversationData(messages = listOf(message))))
        compose.setContent { ChatScreen(state.value, {}) }
        val reading = compose.onNodeWithText(marker, substring = true)
        compose.waitUntil(10_000) { compose.onAllNodesWithText(marker, substring = true).fetchSemanticsNodes().any { it.boundsInRoot.height > 0f } }
        val before = reading.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        compose.mainClock.autoAdvance = false
        try {
            for (count in listOf(2, 80)) {
                val updatedMarker = "$marker ${count.toString().padStart(2, '0')}."
                val text = updatedMarker + "\n\n" + (1..count).joinToString("\n\n") { "New paragraph $it." }
                compose.runOnUiThread { state.value = state.value.withData(state.value.data.copy(messages = listOf(message.copy(content = listOf(ChatContent.Text(text)))))) }
                compose.waitUntil(10_000) {
                    compose.mainClock.advanceTimeByFrame()
                    assertEquals("Growing a short reply must not move its beginning", before,
                        reading.assertIsDisplayed().fetchSemanticsNode().boundsInRoot)
                    compose.onAllNodesWithText(updatedMarker).fetchSemanticsNodes().isNotEmpty()
                }
            }
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.runOnIdle { state.value = ChatState.Ready(state.value.data.copy(completedAssistantMessage = message.completion())) }
        compose.tailAboveComposer("New paragraph 80.")
    }

    @Test
    fun aNewStreamedReplyDoesNotMoveTheReadingPosition() {
        val marker = "Keep reading here."
        val reply = (1..80).joinToString("\n\n") { "Earlier paragraph $it." } + "\n\n$marker"
        val message = ChatMessage(ChatRole.Assistant, listOf(ChatContent.Text(reply)), id = "earlier-reply")
        val state = mutableStateOf<ChatState>(ChatState.Ready(ChatConversationData(messages = listOf(message))))
        compose.setContent { ChatScreen(state.value, {}) }
        compose.waitUntil(10_000) { compose.onAllNodesWithText(marker).fetchSemanticsNodes().any { it.boundsInRoot.height > 0f } }
        val before = compose.onNodeWithText(marker).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnUiThread {
                state.value = ChatState.Responding(state.value.data.copy(messages = state.value.data.messages +
                    ChatMessage(ChatRole.Assistant, listOf(ChatContent.Text("New streamed reply.")), id = "new-reply")))
            }
            repeat(8) {
                compose.mainClock.advanceTimeByFrame()
                val visible = compose.onAllNodesWithText(marker).fetchSemanticsNodes()
                    .map { it.boundsInRoot }.filter { it.height > 0f }
                assertEquals("A new streamed reply must preserve exactly one visible paragraph", listOf(before), visible)
            }
            compose.mainClock.autoAdvance = true
            compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("New streamed reply."))
            compose.waitUntil(10_000) { compose.onAllNodesWithText("New streamed reply.").fetchSemanticsNodes().any { it.boundsInRoot.height > 0f } }
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun newRepliesStayAtBottom() {
        val state = mutableStateOf<ChatState>(ChatState.Ready(ChatConversationData(messages = List(30) { index ->
            ChatMessage(ChatRole.User, listOf(ChatContent.Text("Message $index")), id = "message-$index")
        })))
        compose.setContent { ChatScreen(state.value, {}) }
        compose.onNodeWithText("Message 29").assertIsDisplayed()
        for (index in 1..3) {
            compose.runOnIdle {
                state.value = state.value.withData(state.value.data.copy(messages = state.value.data.messages + ChatMessage(
                    ChatRole.Assistant, listOf(ChatContent.Text("Reply $index")), id = "reply-$index",
                )))
            }
            val reply = compose.onNodeWithText("Reply $index").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val input = compose.onNode(hasSetTextAction()).fetchSemanticsNode().boundsInRoot
            assertTrue("New replies must stay above the composer", reply.bottom < input.top)
            val maximumGap = with(compose.density) { 64.dp.toPx() }
            assertTrue("New replies must remain at the bottom", input.top - reply.bottom < maximumGap)
        }
    }

    @Test
    fun loadingEarlierPartOfTurnPreservesVisibleAnswer() {
        val marker = "Continue reading this answer."
        val continuation = ChatMessage(ChatRole.Assistant, listOf(ChatContent.Text(marker + "\n\n" +
            (1..30).joinToString("\n\n") { "Existing answer paragraph $it." })), id = "answer-continuation")
        val messages = listOf(continuation,
            ChatMessage(ChatRole.User, listOf(ChatContent.Text("Later question.")), id = "later-question"),
            ChatMessage(ChatRole.Assistant, listOf(ChatContent.Text("Later answer.")), id = "later-answer"))
        val state = mutableStateOf<ChatState>(ChatState.Ready(ChatConversationData(messages = messages, hasOlderMessages = true, loadingHistory = true)))
        compose.setContent { ChatScreen(state.value, {}) }
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(marker))
        val before = compose.onNodeWithText(marker).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        compose.runOnIdle {
            state.value = state.value.withData(state.value.data.copy(messages = listOf(
                ChatMessage(ChatRole.User, listOf(ChatContent.Text("Original question.")), id = "original-question"),
                ChatMessage(ChatRole.Assistant, listOf(ChatContent.Text("Earlier part of this answer.")), id = "earlier-answer"),
            ) + messages, hasOlderMessages = false, loadingHistory = false))
        }
        assertEquals("Loading the beginning of a turn must preserve its visible continuation", before,
            compose.onNodeWithText(marker).assertIsDisplayed().fetchSemanticsNode().boundsInRoot)
    }

    @Test
    fun olderPagesPreserveReadingPositionDuringLiveUpdates() = assertPagingPreservesReadingPosition(true)

    @Test
    fun pagesLoadedBeforeNextFramePreserveReadingPosition() = assertPagingPreservesReadingPosition(false)

    private fun assertPagingPreservesReadingPosition(publishLoadingFrame: Boolean) {
        val messages = List(120) { index ->
            ChatMessage(ChatRole.User, listOf(ChatContent.Text("Message $index")), id = "message-$index")
        }
        val state = mutableStateOf<ChatState>(ChatState.Ready(ChatConversationData(
            messages = messages.takeLast(50),
            hasOlderMessages = true,
        )))
        var requests = 0
        compose.setContent {
            ChatScreen(state.value, {}, onLoadOlder = {
                requests++
                if (publishLoadingFrame) state.value = state.value.withData(state.value.data.copy(loadingHistory = true, historyError = null))
            })
        }
        compose.onNodeWithText("Message 119").assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, requests) }
        val history = compose.onNode(hasScrollToIndexAction())
        history.performScrollToNode(hasText("Message 70"))
        compose.waitUntil { requests == 1 }
        val before = compose.onNodeWithText("Message 70").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        compose.runOnIdle {
            state.value = state.value.withData(state.value.data.copy(loadingHistory = true, historyError = null))
            state.value = state.value.withData(state.value.data.copy(
                messages = messages.takeLast(100),
                historyPageRevision = 1,
                loadingHistory = false,
            ))
        }
        val afterPage = compose.onNodeWithText("Message 70").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertEquals("Loading older messages must keep the same reading position", before.top, afterPage.top, 1f)
        compose.runOnIdle {
            assertEquals(1, requests)
            state.value = state.value.withData(state.value.data.copy(messages = state.value.data.messages + ChatMessage(
                ChatRole.Assistant, listOf(ChatContent.Text("New response.")), id = "new-response",
            )))
        }
        val afterReply = compose.onNodeWithText("Message 70").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertEquals("New replies must not move someone reading history", afterPage.top, afterReply.top, 1f)
        history.performScrollToNode(hasText("Message 20"))
        compose.waitUntil { requests == 2 }
        compose.runOnIdle {
            state.value = state.value.withData(state.value.data.copy(loadingHistory = true, historyError = null))
            state.value = state.value.withData(state.value.data.copy(
                messages = messages,
                historyPageRevision = 2,
                hasOlderMessages = false,
                loadingHistory = false,
            ))
        }
        history.performScrollToNode(hasText("Message 0"))
        compose.onNodeWithText("Message 0").assertIsDisplayed()
        compose.runOnIdle { assertEquals(2, requests) }
    }

    @Test
    fun scrollingHistoryDoesNotRecomposeConversationChrome() {
        val messages = List(40) { index ->
            if (index % 2 == 0) {
                ChatMessage(ChatRole.User, listOf(ChatContent.Text("Prompt $index")), id = "user-$index")
            } else {
                ChatMessage(
                    ChatRole.Assistant,
                    listOf(ChatContent.Text("Heading $index\n\n- Item **one** for $index\n- Item two for $index")),
                    id = "assistant-$index",
                )
            }
        }
        val history = ChatHistoryState(
            isStarting = false,
            content = ChatContentState.Messages(chatTimeline(messages)),
        )
        var topBarCompositions = 0
        compose.setContent {
            ChatConversationLayout(
                history = history,
                awaitingSubmittedTurn = false,
                hasError = false,
                onSubmittedTurnShown = {},
                onRequestOlderMessages = { Result.Success(Unit) },
                topBar = {
                    topBarCompositions++
                    Text("Top bar")
                },
                composerContent = { Text("Composer") },
            )
        }
        compose.waitForIdle()
        val settledCompositions = topBarCompositions
        val list = compose.onNode(hasScrollToIndexAction())
        repeat(4) { list.performTouchInput { swipeDown() } }
        compose.waitForIdle()
        repeat(4) { list.performTouchInput { swipeUp() } }
        compose.waitForIdle()
        assertEquals("Scrolling history must not recompose chat chrome", settledCompositions, topBarCompositions)
    }
}
