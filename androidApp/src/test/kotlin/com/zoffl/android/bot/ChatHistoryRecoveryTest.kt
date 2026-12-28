package com.zoffl.android.bot

import android.app.Application
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.junit.rules.RuleChain
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToNode
import com.zoffl.android.bot.gateway.runtime.ChatRole
import com.zoffl.android.bot.stateful.chat.ChatConversationData
import com.zoffl.android.bot.stateful.chat.ChatMessage
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.stateful.chat.withData
import com.zoffl.android.bot.util.UiText
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import com.zoffl.android.bot.stateful.chat.data

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h915dp-xxhdpi")
class ChatHistoryRecoveryTest {
    private val compose = createComposeRule()
    @get:Rule val robolectricRules: RuleChain = robolectricComposeRules(compose)

    @Test
    fun aFailedHistoryRequestKeepsVisibleMessagesWithoutRetrying() {
        val messages = List(70) { index ->
            ChatMessage(ChatRole.User, "Message $index").copy(id = "message-$index")
        }
        val state = mutableStateOf<ChatState>(ChatState.Ready(ChatConversationData(
            messages = messages.takeLast(50),
            hasOlderMessages = true,
        )))
        var requests = 0
        compose.setContent {
            ChatTestScreen(state.value, {}, onLoadOlder = {
                requests++
                state.value = state.value.withData(state.value.data.copy(loadingHistory = true, historyError = null))
            })
        }
        compose.onNodeWithText("Message 69").assertIsDisplayed()
        val history = compose.onNode(hasScrollToIndexAction())
        history.performScrollToNode(hasText("Message 20"))
        compose.waitUntil { requests == 1 }
        compose.onNodeWithTag("content-reload-progress").assertIsDisplayed()
        compose.onNodeWithTag("loading-layer").assertDoesNotExist()
        compose.onNodeWithText("Message 20").assertIsDisplayed()
        val error = "The history connection is unavailable."
        compose.runOnIdle { state.value = state.value.withData(state.value.data.copy(loadingHistory = false, historyError = UiText.Literal(error))) }
        compose.onNodeWithText("Message 20").assertIsDisplayed()
        history.performScrollToNode(hasText(error))
        compose.onNodeWithText(error).assertIsDisplayed()
        compose.onNodeWithText("Retry").assertDoesNotExist()
        history.performScrollToNode(hasText("Message 69"))
        compose.onNodeWithText("Message 69").assertIsDisplayed()
        compose.runOnIdle { assertEquals(1, requests) }
    }
}
