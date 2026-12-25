package com.zoffl.android.bot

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
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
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
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.test.espresso.Espresso.closeSoftKeyboard
import com.zoffl.android.bot.ChatTestScreen as ChatScreen
import com.zoffl.android.bot.gateway.runtime.ChatContent
import com.zoffl.android.bot.gateway.runtime.ChatMessage
import com.zoffl.android.bot.gateway.runtime.ChatRole
import com.zoffl.android.bot.gateway.runtime.CompactionReason
import com.zoffl.android.bot.gateway.runtime.PiActivity
import com.zoffl.android.bot.stateful.chat.ChatConversationData
import com.zoffl.android.bot.stateful.chat.ChatMessage
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.stateful.chat.data
import com.zoffl.android.bot.stateful.chat.withData
import com.zoffl.android.bot.util.UiText
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ChatLayoutTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun chatInputKeepsEightDpAboveTheButtons() {
        compose.setContent { ChatScreen(ChatState.Ready(), {}) }
        compose.assertComposerActionGap()
        compose.onNode(hasSetTextAction()).performTextInput("First line\nSecond line\nThird line")
        compose.assertComposerActionGap()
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

        compose.assertChatOpensWithoutMoving("Message 29")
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
        compose.tailAboveComposer("Existing answer tail.")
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

        compose.assertChatOpensWithoutMoving("Message 29")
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
        val initialTail = compose.tailAboveComposer("Reply in progress.")

        compose.runOnIdle { state.value = state.value.withData(state.value.data.copy(error = UiText.Literal("A request failed. Try again."))) }
        val tailNode = compose.onNodeWithText("Reply in progress.").assertIsDisplayed().fetchSemanticsNode()
        val notice = compose.onNodeWithText("A request failed. Try again.").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue("The reply tail must remain fully above the expanded composer. Tail=${tailNode.boundsInRoot} Notice=$notice",
            tailNode.boundsInRoot.height >= tailNode.size.height - 1f && tailNode.boundsInRoot.bottom < notice.top)
        compose.runOnIdle { state.value = state.value.withData(state.value.data.copy(error = null)) }
        val finalTail = compose.tailAboveComposer("Reply in progress.")
        assertEquals("Shrinking the composer must return the reply to its original bottom position", initialTail, finalTail)
        compose.mainClock.autoAdvance = false
        try {
            repeat(8) { frame ->
                compose.mainClock.advanceTimeByFrame()
                assertEquals("The reply must stop moving after resizing on frame $frame", finalTail,
                    compose.tailAboveComposer("Reply in progress."))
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
        val initialTail = compose.tailAboveComposer("Reply in progress.")

        compose.runOnIdle { height.value = 400.dp }
        compose.tailAboveComposer("Reply in progress.")
        compose.runOnIdle { height.value = 600.dp }
        assertEquals("Restoring the viewport must return the reply to its original bottom position", initialTail,
            compose.tailAboveComposer("Reply in progress."))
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
        val initialTail = compose.tailAboveComposer("Apricot.")
        compose.runOnIdle { height.value = 340.dp }
        compose.tailAboveComposer("Apricot.")
        compose.runOnIdle { height.value = 650.dp }
        assertEquals(initialTail, compose.tailAboveComposer("Apricot."))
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

        compose.runOnIdle { state.value = state.value.withData(state.value.data.copy(error = UiText.Literal("A request failed. Try again."))) }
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
    fun historyExtendsBehindTheComposerAndItsTailRemainsReadable() {
        val messages = List(30) { index ->
            ChatMessage(ChatRole.User, listOf(ChatContent.Text("Message $index")), id = "message-$index")
        }
        compose.setContent { ChatScreen(ChatState.Ready(ChatConversationData(messages = messages)), {}) }
        val history = compose.onNode(hasScrollToIndexAction()).fetchSemanticsNode().boundsInRoot
        val editor = compose.onNode(hasSetTextAction()).fetchSemanticsNode().boundsInRoot
        assertTrue("The history viewport must extend behind the composer", history.bottom > editor.bottom)
        compose.tailAboveComposer("Message 29")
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
}
