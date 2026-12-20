package com.zoffl.mybot


import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.compose.animation.core.animateDpAsState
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
import androidx.compose.ui.layout.LayoutInfo
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.test.assert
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
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import androidx.test.espresso.Espresso.closeSoftKeyboard
import com.zoffl.mybot.gateway.runtime.ChatContent
import com.zoffl.mybot.gateway.runtime.ChatMessage
import com.zoffl.mybot.gateway.runtime.ChatRole
import com.zoffl.mybot.gateway.runtime.CompactionReason
import com.zoffl.mybot.gateway.runtime.CompletedAssistantMessage
import com.zoffl.mybot.gateway.runtime.PiActivity
import com.zoffl.mybot.stateful.chat.ChatConversationData
import com.zoffl.mybot.stateful.chat.ChatMessage
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.stateful.chat.withData
import com.zoffl.mybot.ui.chat.ChatConversationLayout
import com.zoffl.mybot.ui.chat.ChatHistoryState
import com.zoffl.mybot.ui.chat.chatTimeline
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.ChatTestScreen as ChatScreen
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import kotlin.math.abs
import com.zoffl.mybot.stateful.chat.data

class ChatLayoutTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun chatInputKeepsEightDpAboveTheButtons() {
        compose.setContent { ChatScreen(ChatState.Ready(), {}) }
        assertComposerActionGap()
        compose.onNode(hasSetTextAction()).performTextInput("First line\nSecond line\nThird line")
        assertComposerActionGap()
    }

    @Test
    fun keyboardCompositionSurvivesDraftUpdates() {
        val sent = mutableListOf<String>()
        lateinit var connection: InputConnection
        val interceptor = PlatformTextInputInterceptor { request, _ ->
            connection = request.createInputConnection(EditorInfo())
            awaitCancellation()
        }
        compose.setContent {
            InterceptPlatformTextInput(interceptor) {
                ChatScreen(ChatState.Ready(), { sent.add(it) })
            }
        }
        val editor = compose.onNode(hasSetTextAction())
        editor.performClick()
        compose.runOnIdle { assertTrue(connection.setComposingText("Dra", 1)) }
        editor.assert(SemanticsMatcher.expectValue(SemanticsProperties.InputText, AnnotatedString("Dra")))
        compose.runOnIdle { assertTrue(connection.setComposingText("Draft", 1)) }
        editor.assert(SemanticsMatcher.expectValue(SemanticsProperties.InputText, AnnotatedString("Draft")))
        compose.runOnIdle { assertTrue(connection.finishComposingText()) }
        compose.onNodeWithContentDescription("Send").performClick()
        compose.runOnIdle { assertEquals(listOf("Draft"), sent) }
        editor.assert(SemanticsMatcher.expectValue(SemanticsProperties.InputText, AnnotatedString("")))
    }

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
                    ChatScreen(ChatState.Ready(ChatConversationData(messages = messages)), {}, onBack = { showChat.value = false })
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
                ChatScreen(ChatState.Ready(ChatConversationData(messages = messages)), {})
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
    fun asynchronousHistoryOpensAtAnswerTail() {
        val state = mutableStateOf<ChatState>(ChatState.NotStarted())
        compose.setContent { ChatScreen(state.value, {}) }
        compose.runOnIdle {
            state.value = ChatState.Ready(state.value.data.copy(messages = listOf(
                ChatMessage(ChatRole.User, listOf(ChatContent.Text("Existing question.")), id = "existing-user"),
                ChatMessage(ChatRole.Assistant, listOf(ChatContent.Text(
                    (1..80).joinToString("\n\n") { "Existing answer paragraph $it." } + "\n\nExisting answer tail.",
                )), id = "existing-answer"),
            )))
        }
        compose.waitUntil(10_000) { compose.onAllNodesWithText("Existing answer tail.").fetchSemanticsNodes().any { it.boundsInRoot.height > 0f } }
        tailAboveComposer("Existing answer tail.")
    }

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
        assertFirstMessageAtTop("First question.")
        compose.runOnIdle {
            state.value = state.value.withData(state.value.data.copy(messages = listOf(
                ChatMessage(ChatRole.User, listOf(ChatContent.Text("First question.")), id = "native-user"),
                ChatMessage(ChatRole.Assistant, listOf(ChatContent.Text("A reply.")), id = "native-answer"),
            )))
        }
        val saved = compose.onNodeWithText("First question.").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertEquals("Saving the submitted message must preserve its position", user.top, saved.top, 1f)
        closeSoftKeyboard()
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
        closeSoftKeyboard()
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
            assertFirstMessageAtTop("First question.")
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
        assertMessageBottomAtCenter(prompt)
        closeSoftKeyboard()
        compose.waitForIdle()
        assertMessageBottomAtCenter(prompt)
        editor.performClick()
        editor.performTextInput("Draft line one\nDraft line two\nDraft line three\nDraft line four\nDraft line five")
        compose.waitForIdle()
        assertMessageBottomAtCenter(prompt)
        closeSoftKeyboard()
        compose.waitForIdle()
        assertMessageBottomAtCenter(prompt)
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
        closeSoftKeyboard()
        compose.onNodeWithContentDescription("Send").performClick()
        compose.waitForIdle()
        assertMessageBottomAtCenter(prompt)
        compose.runOnIdle { height.value = 400.dp }
        compose.waitForIdle()
        assertMessageBottomAtCenter(prompt)
        compose.runOnIdle { height.value = 600.dp }
        compose.waitForIdle()
        assertMessageBottomAtCenter(prompt)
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
        closeSoftKeyboard()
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
    fun reopeningChatFromHistoryStartsAtBottomWithoutMovingAcrossFrames() {
        val messages = List(30) { index ->
            ChatMessage(ChatRole.User, listOf(ChatContent.Text("Message $index")), id = "message-$index")
        }
        val showChat = mutableStateOf(false)
        compose.setContent {
            val holder = rememberSaveableStateHolder()
            if (showChat.value) {
                holder.SaveableStateProvider("chat") {
                    ChatScreen(ChatState.Ready(ChatConversationData(messages = messages)), {}, onBack = { showChat.value = false })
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
        compose.setContent { ChatScreen(ChatState.Ready(ChatConversationData(messages = messages)), {}, projectName = "Project") }
        val history = compose.onNode(hasScrollToIndexAction())
        val editor = compose.onNode(hasSetTextAction())
        compose.waitUntil(10_000) { compose.onAllNodesWithText("Message 29").fetchSemanticsNodes().any { it.boundsInRoot.height > 0f } }
        val initialLastMessage = compose.onNodeWithText("Message 29").fetchSemanticsNode().boundsInRoot
        assertTrue("The latest message must start above the composer", initialLastMessage.bottom < editor.fetchSemanticsNode().boundsInRoot.top)
        history.performScrollToNode(hasText("Message 0"))
        compose.onNodeWithText("Message 0").assertIsDisplayed()
        compose.onNodeWithContentDescription("Send").assertIsDisplayed()
        compose.onNodeWithText("You").assertDoesNotExist()
        compose.onNodeWithText(BuildConfig.APP_NAME).assertDoesNotExist()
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
        val state = mutableStateOf<ChatState>(ChatState.Responding(ChatConversationData(messages = messages)))
        compose.setContent { ChatScreen(state.value, {}) }
        val initialTail = tailAboveComposer("Reply in progress.")

        compose.runOnIdle { state.value = state.value.withData(state.value.data.copy(error = "A request failed. Try again.")) }
        val tailNode = compose.onNodeWithText("Reply in progress.").assertIsDisplayed().fetchSemanticsNode()
        val notice = compose.onNodeWithText("A request failed. Try again.").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue("The reply tail must remain fully above the expanded composer. Tail=${tailNode.boundsInRoot} Notice=$notice",
            tailNode.boundsInRoot.height >= tailNode.size.height - 1f && tailNode.boundsInRoot.bottom < notice.top)
        compose.runOnIdle { state.value = state.value.withData(state.value.data.copy(error = null)) }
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
                ChatScreen(ChatState.Responding(ChatConversationData(messages = messages)), {})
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
    fun reopenedShortChatKeepsItsReplyVisibleWhenSpaceChanges() {
        val height = mutableStateOf(650.dp)
        val messages = listOf(ChatMessage(ChatRole.User, "Name a fruit."), ChatMessage(ChatRole.Assistant, "Apricot."))
        compose.setContent {
            val animatedHeight = animateDpAsState(height.value)
            Box(Modifier.fillMaxWidth().height(animatedHeight.value)) {
                ChatScreen(ChatState.Ready(ChatConversationData(messages = messages)), {})
            }
        }
        val initialTail = tailAboveComposer("Apricot.")
        compose.runOnIdle { height.value = 340.dp }
        tailAboveComposer("Apricot.")
        compose.runOnIdle { height.value = 650.dp }
        assertEquals(initialTail, tailAboveComposer("Apricot."))
    }

    @Test
    fun composerResizePreservesHistoryWhileResponding() {
        val messages = List(60) { index ->
            ChatMessage(ChatRole.User, listOf(ChatContent.Text("Message $index")), id = "message-$index")
        } + ChatMessage(ChatRole.Assistant, listOf(ChatContent.Text("Reply in progress.")), id = "streaming-reply")
        val state = mutableStateOf<ChatState>(ChatState.Responding(ChatConversationData(messages = messages)))
        val height = mutableStateOf(600.dp)
        compose.setContent {
            Box(Modifier.fillMaxWidth().height(height.value)) {
                ChatScreen(state.value, {})
            }
        }
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(10)
        val before = compose.onNodeWithText("Message 10").assertIsDisplayed().fetchSemanticsNode().boundsInRoot

        compose.runOnIdle { state.value = state.value.withData(state.value.data.copy(error = "A request failed. Try again.")) }
        compose.onNodeWithText("A request failed. Try again.").assertIsDisplayed()
        assertEquals("Growing the composer must preserve the history being read", before,
            compose.onNodeWithText("Message 10").assertIsDisplayed().fetchSemanticsNode().boundsInRoot)
        compose.runOnIdle { state.value = state.value.withData(state.value.data.copy(error = null)) }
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
        compose.setContent { ChatScreen(ChatState.Ready(ChatConversationData(messages = messages)), {}, projectName = "Project") }

        val tailNode = compose.onNodeWithText("Final reply paragraph.").assertIsDisplayed().fetchSemanticsNode()
        val tail = tailNode.boundsInRoot
        val input = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.EditableText)).fetchSemanticsNode().boundsInRoot
        assertTrue("The reply tail must be fully visible above the composer. Tail=$tail Input=$input", tail.height >= tailNode.size.height - 1f && tail.bottom < input.top)
    }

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
        assertMessageBottomAtCenter("Explain this answer.")
        compose.runOnIdle { state.value = state.value.withData(state.value.data.copy(messages = state.value.data.messages + answer)) }
        compose.onNodeWithText(head).assertIsDisplayed()
        val area = chatAreaBounds()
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
        tailAboveComposer(tail)

        compose.onNode(hasScrollToIndexAction()).performTouchInput { swipeDown() }
        val area = chatAreaBounds()
        assertTrue("Dragging within the reply must move its tail out of view",
            compose.onAllNodesWithText(tail).fetchSemanticsNodes().none { it.boundsInRoot.bottom in area.top..area.bottom })

        compose.runOnIdle { state.value = state.value.withData(state.value.data.copy(completedAssistantMessage = reply.completion())) }
        tailAboveComposer(tail)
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
        val tail = tailAboveComposer("Latest streamed paragraph 99.")
        compose.runOnIdle { state.value = state.value.withData(state.value.data.copy(agentBusy = true)) }
        assertEquals(tail, tailAboveComposer("Latest streamed paragraph 99."))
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
        tailAboveComposer("New paragraph 80.")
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
            closeSoftKeyboard()
            compose.onNodeWithContentDescription("Send").performClick()
            if (previous == null) assertFirstMessageAtTop(prompt) else assertMessageBottomAtCenter(prompt)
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
        closeSoftKeyboard()
        compose.waitForIdle()
        val tailText = "Message ${messageCount - 1}"
        val initialTail = tailAboveComposer(tailText)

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
            assertMessageBottomAtCenter(prompt)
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
        assertMessageBottomAtCenter("Explain the next step.")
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
        tailAboveComposer("More reply content 80.")
    }

    private fun messageBubbleBounds(marker: String): Rect =
        compose.onNodeWithText(marker, useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode().parent!!.boundsInRoot

    private fun ChatMessage.completion(): CompletedAssistantMessage {
        val messageId = checkNotNull(id)
        return CompletedAssistantMessage("entry:$messageId:0", messageId)
    }

    private fun chatAreaBounds(): Rect {
        val header = compose.onNodeWithContentDescription("Back").fetchSemanticsNode().layoutInfo
        val editor = compose.onNode(hasSetTextAction()).fetchSemanticsNode().layoutInfo
        val headerParents = generateSequence(header) { it.parentInfo }.toList()
        val editorParents = generateSequence(editor) { it.parentInfo }.toList()
        val shared = headerParents.first { parent -> editorParents.any { it === parent } }
        val headerBounds = layoutBounds(headerParents.first { it.parentInfo === shared })
        val composerBounds = layoutBounds(editorParents.first { it.parentInfo === shared })
        return Rect(headerBounds.left, headerBounds.bottom, headerBounds.right, composerBounds.top)
    }

    private fun layoutBounds(layout: LayoutInfo): Rect =
        (layout.getModifierInfo().firstOrNull()?.coordinates ?: layout.coordinates).boundsInRoot()

    private fun assertComposerActionGap() {
        val editor = compose.onNode(hasSetTextAction()).fetchSemanticsNode().boundsInRoot
        val attach = compose.onNodeWithContentDescription("Attach image").fetchSemanticsNode().layoutInfo
        val send = compose.onNodeWithContentDescription("Send").fetchSemanticsNode().layoutInfo
        val sendParents = generateSequence(send) { it.parentInfo }.toList()
        val buttons = generateSequence(attach) { it.parentInfo }.first { parent -> sendParents.any { it === parent } }
        val expected = with(compose.density) { 8.dp.roundToPx().toFloat() }
        assertEquals("Gap between chat input and buttons", expected, layoutBounds(buttons).top - editor.bottom, 1f)
    }

    private fun assertFirstMessageAtTop(marker: String) {
        val bubble = messageBubbleBounds(marker)
        val area = chatAreaBounds()
        val maximumGap = with(compose.density) { 24.dp.toPx() }
        assertTrue("The first message must start at the top of the chat. Bubble=$bubble Area=$area",
            bubble.top - area.top in 0f..maximumGap)
    }

    private fun assertMessageBottomAtCenter(marker: String) {
        val bubble = messageBubbleBounds(marker)
        val area = chatAreaBounds()
        assertEquals("The sent bubble bottom must match the chat center. Bubble=$bubble Area=$area",
            area.center.y, bubble.bottom, 1f)
        assertTrue("The sent bubble must stay above the composer", bubble.bottom < area.bottom)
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
    fun historyExtendsBehindTheComposerAndItsTailRemainsReadable() {
        val messages = List(30) { index ->
            ChatMessage(ChatRole.User, listOf(ChatContent.Text("Message $index")), id = "message-$index")
        }
        compose.setContent { ChatScreen(ChatState.Ready(ChatConversationData(messages = messages)), {}) }
        val history = compose.onNode(hasScrollToIndexAction()).fetchSemanticsNode().boundsInRoot
        val editor = compose.onNode(hasSetTextAction()).fetchSemanticsNode().boundsInRoot
        assertTrue("The history viewport must extend behind the composer", history.bottom > editor.bottom)
        tailAboveComposer("Message 29")
    }

    @Test
    fun historyExtendsBehindTheTopBarAndItsBeginningClearsTheNotice() {
        val messages = List(30) { index ->
            ChatMessage(ChatRole.User, listOf(ChatContent.Text("Message $index")), id = "message-$index")
        }
        val notice = "1 scheduled task"
        compose.setContent { ChatScreen(ChatState.Ready(ChatConversationData(messages = messages)), {}, scheduledRuns = 1) }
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
        val state = mutableStateOf<ChatState>(ChatState.Ready(ChatConversationData(messages = listOf(ChatMessage(ChatRole.User, "Hello.")))))
        compose.setContent { ChatScreen(state.value, {}, projectName = "Project") }
        val title = compose.onNodeWithText("Project").fetchSemanticsNode().boundsInRoot
        val back = compose.onNodeWithContentDescription("Back").fetchSemanticsNode().boundsInRoot
        compose.onNodeWithText("New").assertDoesNotExist()
        for ((activity, message) in listOf(
            PiActivity.Working to "Working...",
            PiActivity.Compacting(CompactionReason.Manual) to "Compacting (manual)...",
            PiActivity.Idle to "",
        )) {
            compose.runOnIdle { state.value = state.value.withData(state.value.data.copy(activity = activity, activityMessage = message)) }
            if (message.isNotEmpty()) compose.onNodeWithContentDescription("${BuildConfig.APP_NAME} status: $message").assertIsDisplayed()
            assertEquals("Status changes must not move the title", title, compose.onNodeWithText("Project").fetchSemanticsNode().boundsInRoot)
            assertEquals("Status changes must not move Back", back, compose.onNodeWithContentDescription("Back").fetchSemanticsNode().boundsInRoot)
            compose.onNodeWithText("New").assertDoesNotExist()
        }
    }

    @Test
    fun shortConversationStaysAtBottom() {
        val messages = listOf(ChatMessage(ChatRole.User, "Hello."), ChatMessage(ChatRole.Assistant, "Short reply."))
        compose.setContent { ChatScreen(ChatState.Ready(ChatConversationData(messages = messages)), {}, projectName = "Project") }

        val reply = compose.onNodeWithText("Short reply.").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val input = compose.onNode(hasSetTextAction()).fetchSemanticsNode().boundsInRoot
        val maximumGap = with(compose.density) { 64.dp.toPx() }
        assertTrue("A short conversation must sit just above the composer. Reply=$reply Input=$input", input.top - reply.bottom in 0f..maximumGap)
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
            timeline = chatTimeline(messages),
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
