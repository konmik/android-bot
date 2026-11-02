package com.zoffl.mybot

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToNode
import com.zoffl.mybot.stateful.chat.ChatMessage
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatRole
import com.zoffl.mybot.stateful.chat.ChatState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class ChatHistoryCompactionTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun aHistoryResponseWhoseCompactedWindowLostTheVisibleAnchorKeepsRecentMessagesUsable() {
        val messages = List(200) { index ->
            ChatMessage(ChatRole.User, "Message $index").copy(id = "message-$index")
        }
        val state = mutableStateOf(ChatState(phase = ChatPhase.Ready, messages = messages.takeLast(50),
            hasOlderMessages = true, historyCursor = "message-150"))
        var requests = 0
        compose.setContent {
            ChatTestScreen(state.value, {}, onLoadOlder = {
                requests++
                state.value = state.value.copy(loadingHistory = true, historyError = null)
            })
        }
        compose.onNodeWithText("Message 199").assertIsDisplayed()
        val history = compose.onNode(hasScrollToIndexAction())
        history.performScrollToNode(hasText("Message 150"))
        compose.waitUntil(5_000) { requests == 1 }
        compose.onNodeWithText("Message 150").assertIsDisplayed()
        compose.runOnIdle {
            state.value = state.value.copy(messages = messages.takeLast(10), historyCursor = "message-190",
                hasOlderMessages = false, loadingHistory = false)
        }
        history.performScrollToNode(hasText("Message 190"))
        compose.onNodeWithText("Message 190").assertIsDisplayed()
        compose.onNodeWithText("Message 150").assertDoesNotExist()
        history.performScrollToNode(hasText("Message 199"))
        compose.onNodeWithText("Message 199").assertIsDisplayed()
        compose.runOnIdle { assertEquals(1, requests) }
    }
}
