package com.zoffl.mybot

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.geometry.Rect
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
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import androidx.test.espresso.Espresso.closeSoftKeyboard
import com.zoffl.mybot.chat.ChatMessage
import com.zoffl.mybot.chat.ChatContent
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ChatRole
import com.zoffl.mybot.chat.ChatState
import com.zoffl.mybot.chat.PiActivity
import com.zoffl.mybot.ui.chat.ChatScreen
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class ChatLayoutTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun openingChatStartsAtBottomWithoutMovingAcrossFrames() {
        val messages = List(30) { index ->
            ChatMessage(ChatRole.User, listOf(ChatContent.Text("Message $index")), id = "message-$index")
        }
        val showChat = mutableStateOf(false)
        compose.setContent {
            val holder = rememberSaveableStateHolder()
            if (showChat.value) {
                holder.SaveableStateProvider("chat") {
                    ChatScreen(ChatState(phase = ChatPhase.Ready, messages = messages), {}, onBack = { showChat.value = false })
                }
            } else {
                Button(onClick = { showChat.value = true }) { Text("Open chat") }
            }
        }

        assertChatOpensWithoutMoving("Message 29")
    }

    @Test
    fun openingAssistantReplyShowsItsTailWithoutIntermediateHistory() {
        val reply = (1..80).joinToString("\n\n") { "Reply paragraph $it." } + "\n\nFinal reply paragraph."
        val messages = listOf(ChatMessage(ChatRole.User, "Previous history."), ChatMessage(ChatRole.Assistant, reply))
        val showChat = mutableStateOf(false)
        compose.setContent {
            if (showChat.value) {
                ChatScreen(ChatState(phase = ChatPhase.Ready, messages = messages), {})
            } else {
                Button(onClick = { showChat.value = true }) { Text("Open chat") }
            }
        }
        compose.mainClock.autoAdvance = false
        try {
            compose.onNodeWithText("Open chat").performClick()
            compose.waitUntil(10_000) {
                compose.mainClock.advanceTimeByFrame()
                val tail = compose.onAllNodesWithText("Final reply paragraph.").fetchSemanticsNodes().firstOrNull()
                if (tail == null || tail.boundsInRoot.height == 0f) {
                    assertTrue("Opening must not show older history while the reply is loading", compose.onAllNodesWithText("Previous history.").fetchSemanticsNodes().isEmpty())
                    false
                } else {
                    true
                }
            }
            val initial = compose.onNodeWithText("Final reply paragraph.").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val editor = compose.onNode(hasSetTextAction()).fetchSemanticsNode().boundsInRoot
            val maximumGap = with(compose.density) { 64.dp.toPx() }
            assertTrue("The first visible reply must end above the composer", editor.top - initial.bottom in 0f..maximumGap)
            repeat(8) {
                compose.mainClock.advanceTimeByFrame()
                val tail = compose.onNodeWithText("Final reply paragraph.").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                assertEquals("The visible reply must not move after opening", initial.bottom, tail.bottom, 1f)
            }
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun reopeningChatFromHistoryStartsAtBottomWithoutMovingAcrossFrames() {
        val messages = List(30) { index ->
            ChatMessage(ChatRole.User, listOf(ChatContent.Text("Message $index")), id = "message-$index")
        }
        val showChat = mutableStateOf(false)
        compose.setContent {
            val holder = rememberSaveableStateHolder()
            if (showChat.value) {
                holder.SaveableStateProvider("chat") {
                    ChatScreen(ChatState(phase = ChatPhase.Ready, messages = messages), {}, onBack = { showChat.value = false })
                }
            } else {
                Button(onClick = { showChat.value = true }) { Text("Open chat") }
            }
        }
        compose.onNodeWithText("Open chat").performClick()
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Message 0"))
        compose.onNodeWithText("Message 0").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Open chat").assertIsDisplayed()

        assertChatOpensWithoutMoving("Message 29")
    }

    private fun assertChatOpensWithoutMoving(latestMessage: String) {
        compose.mainClock.autoAdvance = false
        try {
            compose.onNodeWithText("Open chat").performClick()
            compose.mainClock.advanceTimeByFrame()
            val latest = compose.onNodeWithText(latestMessage).assertIsDisplayed().fetchSemanticsNode()
            val initialMessage = latest.boundsInRoot
            val initialEditor = compose.onNode(hasSetTextAction()).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val maximumGap = with(compose.density) { 64.dp.toPx() }
            assertTrue("The latest message must be fully visible on the opening frame", initialMessage.height >= latest.size.height - 1f)
            assertTrue("The opening frame must place the latest message just above the composer. Message=$initialMessage Editor=$initialEditor", initialEditor.top - initialMessage.bottom in 0f..maximumGap)
            repeat(8) { frame ->
                compose.mainClock.advanceTimeByFrame()
                val message = compose.onNodeWithText(latestMessage).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                val editor = compose.onNode(hasSetTextAction()).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                assertEquals("The latest message must not move after the opening frame $frame", initialMessage.top, message.top, 1f)
                assertEquals("The latest message bottom must not move after the opening frame $frame", initialMessage.bottom, message.bottom, 1f)
                assertEquals("The composer must not move after the opening frame $frame", initialEditor.top, editor.top, 1f)
                assertEquals("The composer bottom must not move after the opening frame $frame", initialEditor.bottom, editor.bottom, 1f)
            }
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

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
    fun respondingTailStaysAboveGrowingComposer() {
        val messages = List(30) { index ->
            ChatMessage(ChatRole.User, listOf(ChatContent.Text("Message $index")), id = "message-$index")
        } + ChatMessage(ChatRole.Assistant, listOf(ChatContent.Text("Reply in progress.")), id = "streaming-reply")
        val state = mutableStateOf(ChatState(phase = ChatPhase.Responding, messages = messages))
        compose.setContent { ChatScreen(state.value, {}) }
        val initialTail = tailAboveComposer("Reply in progress.")

        compose.runOnIdle { state.value = state.value.copy(requiresDeviceControlAccess = true) }
        val tailNode = compose.onNodeWithText("Reply in progress.").assertIsDisplayed().fetchSemanticsNode()
        val notice = compose.onNodeWithText("Device control needs accessibility access.").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue("The reply tail must remain fully above the expanded composer. Tail=${tailNode.boundsInRoot} Notice=$notice",
            tailNode.boundsInRoot.height >= tailNode.size.height - 1f && tailNode.boundsInRoot.bottom < notice.top)
        compose.runOnIdle { state.value = state.value.copy(requiresDeviceControlAccess = false) }
        val finalTail = tailAboveComposer("Reply in progress.")
        assertEquals("Shrinking the composer must return the reply to its original bottom position", initialTail, finalTail)
        compose.mainClock.autoAdvance = false
        try {
            repeat(8) { frame ->
                compose.mainClock.advanceTimeByFrame()
                assertEquals("The reply must stop moving after resizing on frame $frame", finalTail,
                    tailAboveComposer("Reply in progress."))
            }
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun respondingTailStaysAboveComposerWhenViewportShrinks() {
        val messages = List(30) { index ->
            ChatMessage(ChatRole.User, listOf(ChatContent.Text("Message $index")), id = "message-$index")
        } + ChatMessage(ChatRole.Assistant, listOf(ChatContent.Text("Reply in progress.")), id = "streaming-reply")
        val height = mutableStateOf(600.dp)
        compose.setContent {
            Box(Modifier.fillMaxWidth().height(height.value)) {
                ChatScreen(ChatState(phase = ChatPhase.Responding, messages = messages), {})
            }
        }
        val initialTail = tailAboveComposer("Reply in progress.")

        compose.runOnIdle { height.value = 400.dp }
        tailAboveComposer("Reply in progress.")
        compose.runOnIdle { height.value = 600.dp }
        assertEquals("Restoring the viewport must return the reply to its original bottom position", initialTail,
            tailAboveComposer("Reply in progress."))
    }

    @Test
    fun composerResizePreservesHistoryWhileResponding() {
        val messages = List(60) { index ->
            ChatMessage(ChatRole.User, listOf(ChatContent.Text("Message $index")), id = "message-$index")
        } + ChatMessage(ChatRole.Assistant, listOf(ChatContent.Text("Reply in progress.")), id = "streaming-reply")
        val state = mutableStateOf(ChatState(phase = ChatPhase.Responding, messages = messages))
        val height = mutableStateOf(600.dp)
        compose.setContent {
            Box(Modifier.fillMaxWidth().height(height.value)) {
                ChatScreen(state.value, {})
            }
        }
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Message 10"))
        val before = compose.onNodeWithText("Message 10").assertIsDisplayed().fetchSemanticsNode().boundsInRoot

        compose.runOnIdle { state.value = state.value.copy(requiresDeviceControlAccess = true) }
        compose.onNodeWithText("Device control needs accessibility access.").assertIsDisplayed()
        assertEquals("Growing the composer must preserve the history being read", before,
            compose.onNodeWithText("Message 10").assertIsDisplayed().fetchSemanticsNode().boundsInRoot)
        compose.runOnIdle { state.value = state.value.copy(requiresDeviceControlAccess = false) }
        assertEquals("Shrinking the composer must preserve the history being read", before,
            compose.onNodeWithText("Message 10").assertIsDisplayed().fetchSemanticsNode().boundsInRoot)
        compose.runOnIdle { height.value = 400.dp }
        assertEquals("Shrinking the viewport must preserve the history being read", before,
            compose.onNodeWithText("Message 10").assertIsDisplayed().fetchSemanticsNode().boundsInRoot)
        compose.runOnIdle { height.value = 600.dp }
        assertEquals("Restoring the viewport must preserve the history being read", before,
            compose.onNodeWithText("Message 10").assertIsDisplayed().fetchSemanticsNode().boundsInRoot)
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
    fun streamingAssistantReplyPreservesReadingPositionAcrossGrowthAndCompletionFrames() {
        val marker = "Reading this paragraph."
        var reply = (1..80).joinToString("\n\n") { "Streamed paragraph $it." } + "\n\n$marker"
        val message = ChatMessage(ChatRole.Assistant, listOf(ChatContent.Text(reply)), id = "streaming-reply")
        val state = mutableStateOf(ChatState(phase = ChatPhase.Responding, messages = listOf(message)))
        compose.setContent { ChatScreen(state.value, {}, projectName = "Project") }
        compose.waitUntil(10_000) { compose.onAllNodesWithText(marker).fetchSemanticsNodes().any { it.boundsInRoot.height > 0f } }
        val initialBounds = compose.onNodeWithText(marker).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        compose.mainClock.autoAdvance = false
        try {
            for (paragraphs in listOf(90, 100)) {
                val newMarker = "Latest streamed paragraph $paragraphs."
                reply += "\n\n" + ((paragraphs - 9)..paragraphs).joinToString("\n\n") { "Streamed paragraph $it." } + "\n\n$newMarker"
                compose.runOnUiThread {
                    state.value = state.value.copy(messages = listOf(message.copy(content = listOf(ChatContent.Text(reply)))))
                }
                compose.waitUntil(10_000) {
                    compose.mainClock.advanceTimeByFrame()
                    val bounds = compose.onNodeWithText(marker).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                    assertEquals("Streaming must not move the paragraph being read", initialBounds, bounds)
                    compose.onAllNodesWithText(newMarker).fetchSemanticsNodes().isNotEmpty()
                }
                repeat(8) { frame ->
                    compose.mainClock.advanceTimeByFrame()
                    assertEquals("Streaming must preserve the reading position on frame $frame", initialBounds,
                        compose.onNodeWithText(marker).assertIsDisplayed().fetchSemanticsNode().boundsInRoot)
                }
            }
            compose.runOnUiThread { state.value = state.value.copy(phase = ChatPhase.Ready) }
            repeat(8) { frame ->
                compose.mainClock.advanceTimeByFrame()
                assertEquals("Completion must preserve the reading position on frame $frame", initialBounds,
                    compose.onNodeWithText(marker).assertIsDisplayed().fetchSemanticsNode().boundsInRoot)
            }
            compose.mainClock.autoAdvance = true
            compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Latest streamed paragraph 100."))
            compose.onNodeWithText("Latest streamed paragraph 100.").assertIsDisplayed()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun aShortStreamedReplyStaysStillAsItBecomesLongAndFinishes() {
        val marker = "Read the beginning here."
        val message = ChatMessage(ChatRole.Assistant, listOf(ChatContent.Text(marker)), id = "short-stream")
        val state = mutableStateOf(ChatState(phase = ChatPhase.Responding, messages = listOf(message)))
        compose.setContent { ChatScreen(state.value, {}) }
        compose.waitUntil(10_000) { compose.onAllNodesWithText(marker).fetchSemanticsNodes().any { it.boundsInRoot.height > 0f } }
        val before = compose.onNodeWithText(marker).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        compose.mainClock.autoAdvance = false
        try {
            for (count in listOf(2, 80)) {
                val tail = "New paragraph $count."
                val text = marker + "\n\n" + (1..count).joinToString("\n\n") { "New paragraph $it." }
                compose.runOnUiThread { state.value = state.value.copy(messages = listOf(message.copy(content = listOf(ChatContent.Text(text))))) }
                compose.waitUntil(10_000) {
                    compose.mainClock.advanceTimeByFrame()
                    assertEquals("Growing a short reply must not move its beginning", before,
                        compose.onNodeWithText(marker).assertIsDisplayed().fetchSemanticsNode().boundsInRoot)
                    compose.onAllNodesWithText(tail).fetchSemanticsNodes().isNotEmpty()
                }
            }
            compose.runOnUiThread { state.value = state.value.copy(phase = ChatPhase.Ready) }
            repeat(8) {
                compose.mainClock.advanceTimeByFrame()
                assertEquals("Finishing the reply must not move its beginning", before,
                    compose.onNodeWithText(marker).assertIsDisplayed().fetchSemanticsNode().boundsInRoot)
            }
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun aNewStreamedReplyDoesNotMoveTheReadingPosition() {
        val marker = "Keep reading here."
        val reply = (1..80).joinToString("\n\n") { "Earlier paragraph $it." } + "\n\n$marker"
        val message = ChatMessage(ChatRole.Assistant, listOf(ChatContent.Text(reply)), id = "earlier-reply")
        val state = mutableStateOf(ChatState(phase = ChatPhase.Ready, messages = listOf(message)))
        compose.setContent { ChatScreen(state.value, {}) }
        compose.waitUntil(10_000) { compose.onAllNodesWithText(marker).fetchSemanticsNodes().any { it.boundsInRoot.height > 0f } }
        val before = compose.onNodeWithText(marker).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnUiThread {
                state.value = state.value.copy(phase = ChatPhase.Responding, messages = state.value.messages +
                    ChatMessage(ChatRole.Assistant, listOf(ChatContent.Text("New streamed reply.")), id = "new-reply"))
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
    fun sendingAfterLongAssistantReplyKeepsBothMessagesVisibleWithoutLaterCorrection() {
        val marker = "Final reply paragraph."
        val reply = (1..80).joinToString("\n\n") { "Reply paragraph $it." } + "\n\n$marker"
        val assistant = ChatMessage(ChatRole.Assistant, listOf(ChatContent.Text(reply)), id = "assistant-reply")
        val state = mutableStateOf(ChatState(phase = ChatPhase.Ready, messages = listOf(assistant)))
        compose.setContent { ChatScreen(state.value, {}) }
        compose.waitForIdle()
        compose.waitUntil(10_000) { compose.onAllNodesWithText(marker).fetchSemanticsNodes().any { it.boundsInRoot.height > 0f } }
        tailAboveComposer(marker)

        compose.mainClock.autoAdvance = false
        try {
            compose.runOnUiThread {
                state.value = state.value.copy(
                    phase = ChatPhase.Responding,
                    messages = state.value.messages + ChatMessage(ChatRole.User, listOf(ChatContent.Text("Continue.")), id = "next-user-message"),
                )
            }
            compose.mainClock.advanceTimeByFrame()
            val user = tailAboveComposer("Continue.")
            val assistantTail = compose.onNodeWithText(marker).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue("The previous reply tail must remain visible above the new message on its first frame", assistantTail.height > 0f && assistantTail.bottom < user.top)
            repeat(8) { frame ->
                compose.mainClock.advanceTimeByFrame()
                val currentUser = tailAboveComposer("Continue.")
                val currentAssistant = compose.onNodeWithText(marker).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                assertEquals("The new message must not move after its first frame $frame", user, currentUser)
                assertEquals("The previous reply must not collapse or move on frame $frame", assistantTail, currentAssistant)
            }
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    private fun tailAboveComposer(marker: String): Rect {
        val node = compose.onNodeWithText(marker).assertIsDisplayed().fetchSemanticsNode()
        val tail = node.boundsInRoot
        val input = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.EditableText)).fetchSemanticsNode().boundsInRoot
        val maximumGap = with(compose.density) { 64.dp.toPx() }
        assertTrue("The reply tail must be fully visible above the composer. Tail=$tail Input=$input", tail.height >= node.size.height - 1f && input.top - tail.bottom in 0f..maximumGap)
        return tail
    }

    @Test
    fun historyExtendsBehindTheFloatingComposer() {
        val messages = List(30) { index ->
            ChatMessage(ChatRole.User, listOf(ChatContent.Text("Message $index")), id = "message-$index")
        }
        compose.setContent { ChatScreen(ChatState(phase = ChatPhase.Ready, messages = messages), {}) }
        val history = compose.onNode(hasScrollToIndexAction()).fetchSemanticsNode().boundsInRoot
        val editor = compose.onNode(hasSetTextAction()).fetchSemanticsNode().boundsInRoot
        assertTrue("The history viewport must extend behind the floating input", history.bottom > editor.bottom)
        tailAboveComposer("Message 29")
    }

    @Test
    fun historyExtendsBehindTheTopBarAndItsBeginningClearsTheNotice() {
        val messages = List(30) { index ->
            ChatMessage(ChatRole.User, listOf(ChatContent.Text("Message $index")), id = "message-$index")
        }
        val notice = "A notice that belongs below the floating controls."
        compose.setContent { ChatScreen(ChatState(phase = ChatPhase.Ready, messages = messages), {}, notice = notice) }
        val history = compose.onNode(hasScrollToIndexAction())
        val viewport = history.fetchSemanticsNode().boundsInRoot
        val back = compose.onNodeWithContentDescription("Back").fetchSemanticsNode().boundsInRoot
        assertTrue("History must continue beneath the floating top bar", viewport.top < back.top)
        history.performScrollToIndex(0)
        val first = compose.onNodeWithText("Message 0").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val noticeBounds = compose.onNodeWithText(notice).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue("The conversation beginning must clear the full top bar and notice", first.top > noticeBounds.bottom)
    }

    @Test
    fun statusChangesKeepTheTitleAndFloatingControlsInPlace() {
        val state = mutableStateOf(ChatState(phase = ChatPhase.Ready, messages = listOf(ChatMessage(ChatRole.User, "Hello."))))
        compose.setContent { ChatScreen(state.value, {}, projectName = "Project") }
        val title = compose.onNodeWithText("Project").fetchSemanticsNode().boundsInRoot
        val back = compose.onNodeWithContentDescription("Back").fetchSemanticsNode().boundsInRoot
        val new = compose.onNodeWithText("New").fetchSemanticsNode().boundsInRoot
        for (activity in listOf(PiActivity.Working, PiActivity.BranchSummary, PiActivity.Idle)) {
            compose.runOnIdle { state.value = state.value.copy(activity = activity) }
            if (activity == PiActivity.Working) compose.onNodeWithContentDescription("Pi status: Working").assertIsDisplayed()
            if (activity == PiActivity.BranchSummary) compose.onNodeWithContentDescription("Pi status: Summarizing branch...").assertIsDisplayed()
            assertEquals("Status changes must not move the title", title, compose.onNodeWithText("Project").fetchSemanticsNode().boundsInRoot)
            assertEquals("Status changes must not move Back", back, compose.onNodeWithContentDescription("Back").fetchSemanticsNode().boundsInRoot)
            assertEquals("Status changes must not move New", new, compose.onNodeWithText("New").fetchSemanticsNode().boundsInRoot)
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
