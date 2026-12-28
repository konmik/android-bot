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
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToNode
import com.zoffl.android.bot.gateway.runtime.ChatRole
import com.zoffl.android.bot.stateful.chat.ChatConversationData
import com.zoffl.android.bot.stateful.chat.ChatMessage
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.stateful.chat.withData
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import com.zoffl.android.bot.stateful.chat.data

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h915dp-xxhdpi")
class ChatHistoryCompactionTest {
    private val compose = createComposeRule()
    @get:Rule val robolectricRules: RuleChain = robolectricComposeRules(compose)

    @Test
    fun aHistoryResponseWhoseCompactedWindowLostTheVisibleAnchorKeepsRecentMessagesUsable() {
        val messages = List(200) { index ->
            ChatMessage(ChatRole.User, "Message $index").copy(id = "message-$index")
        }
        val state = mutableStateOf<ChatState>(ChatState.Ready(ChatConversationData(messages = messages.takeLast(50),
            hasOlderMessages = true)))
        var requests = 0
        compose.setContent {
            ChatTestScreen(state.value, {}, onLoadOlder = {
                requests++
                state.value = state.value.withData(state.value.data.copy(loadingHistory = true, historyError = null))
            })
        }
        compose.onNodeWithText("Message 199").assertIsDisplayed()
        val history = compose.onNode(hasScrollToIndexAction())
        history.performScrollToNode(hasText("Message 150"))
        compose.waitUntil(5_000) { requests == 1 }
        compose.onNodeWithText("Message 150").assertIsDisplayed()
        compose.runOnIdle {
            state.value = state.value.withData(state.value.data.copy(messages = messages.takeLast(10), historyPageRevision = 1,
                hasOlderMessages = false, loadingHistory = false))
        }
        history.performScrollToNode(hasText("Message 190"))
        compose.onNodeWithText("Message 190").assertIsDisplayed()
        compose.onNodeWithText("Message 150").assertDoesNotExist()
        history.performScrollToNode(hasText("Message 199"))
        compose.onNodeWithText("Message 199").assertIsDisplayed()
        compose.runOnIdle { assertEquals(1, requests) }
    }
}
