package com.zoffl.mybot

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import com.zoffl.mybot.stateful.chat.ChatMessage
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatRole
import com.zoffl.mybot.stateful.chat.ChatState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class ChatHistoryRecoveryTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun failedHistoryRequestsCanBeRetriedWithoutLosingVisibleMessages() {
        val messages = List(70) { index ->
            ChatMessage(ChatRole.User, "Message $index").copy(id = "message-$index")
        }
        val state = mutableStateOf(ChatState(
            phase = ChatPhase.Ready,
            messages = messages.takeLast(50),
            hasOlderMessages = true,
        ))
        var requests = 0
        compose.setContent {
            ChatTestScreen(state.value, {}, onLoadOlder = {
                requests++
                state.value = state.value.copy(loadingHistory = true, historyError = null)
            })
        }
        compose.onNodeWithText("Message 69").assertIsDisplayed()
        val history = compose.onNode(hasScrollToIndexAction())
        history.performScrollToNode(hasText("Message 20"))
        compose.waitUntil { requests == 1 }
        compose.onNodeWithTag("content-reload-progress").assertIsDisplayed()
        compose.onNodeWithTag("loading-layer").assertDoesNotExist()
        compose.onNodeWithText("Message 20").assertIsDisplayed()
        for ((index, error) in listOf("Could not write the history request.", "The history connection is unavailable.").withIndex()) {
            compose.runOnIdle { state.value = state.value.copy(loadingHistory = false, historyError = error) }
            compose.onNodeWithText("Message 20").assertIsDisplayed()
            history.performScrollToNode(hasText("Retry"))
            compose.onNodeWithText(error).assertIsDisplayed()
            compose.onNodeWithText("Retry").performClick()
            compose.waitUntil { requests == index + 2 }
        }
        compose.runOnIdle {
            state.value = state.value.copy(messages = messages, loadingHistory = false,
                historyPageRevision = 1, hasOlderMessages = false)
        }
        history.performScrollToNode(hasText("Message 0"))
        compose.onNodeWithText("Message 0").assertIsDisplayed()
        history.performScrollToNode(hasText("Message 69"))
        compose.onNodeWithText("Message 69").assertIsDisplayed()
        compose.runOnIdle { assertEquals(3, requests) }
    }
}
