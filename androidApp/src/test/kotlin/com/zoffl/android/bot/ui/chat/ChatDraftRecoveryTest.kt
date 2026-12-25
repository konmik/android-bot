package com.zoffl.android.bot.ui.chat

import android.app.Application
import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.zoffl.android.bot.gateway.runtime.ChatPrompt
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.UiText
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ChatDraftRecoveryTest {
    private val composeRule = createComposeRule()

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(
        object : TestWatcher() {
            override fun starting(description: Description) {
                val app = RuntimeEnvironment.getApplication()
                Shadows.shadowOf(app.packageManager).addActivityIfNotPresent(
                    ComponentName(app, ComponentActivity::class.java),
                )
            }
        },
    ).around(composeRule)

    @Test
    fun restoresRejectedSubmittedDraftAfterStateRestoration() {
        val conversationState = MutableStateFlow(readyConversation())
        val model = mockChatModel(conversationState)
        val restoration = StateRestorationTester(composeRule)

        restoration.setContent {
            val state by conversationState.collectAsState()
            MaterialTheme {
                ChatContent(state = state, chatModel = model)
            }
        }

        composeRule.onNodeWithText("Message").performTextInput("Retry after rotate")
        composeRule.onNodeWithContentDescription("Send").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Message").assertIsDisplayed()

        restoration.emulateSavedInstanceStateRestore()
        composeRule.waitForIdle()

        conversationState.value = conversationState.value.copy(
            rejectedPrompt = RejectedChatPrompt("r1", ChatPrompt("Retry after rotate", emptyList())),
        )
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Retry after rotate").assertIsDisplayed()
    }

    @Test
    fun ignoresLateRejectionAfterEditAndStateRestoration() {
        val conversationState = MutableStateFlow(readyConversation())
        val model = mockChatModel(conversationState)
        val restoration = StateRestorationTester(composeRule)

        restoration.setContent {
            val state by conversationState.collectAsState()
            MaterialTheme {
                ChatContent(state = state, chatModel = model)
            }
        }

        composeRule.onNodeWithText("Message").performTextInput("Original draft")
        composeRule.onNodeWithContentDescription("Send").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Message").performTextInput(" ")
        composeRule.waitForIdle()

        restoration.emulateSavedInstanceStateRestore()
        composeRule.waitForIdle()

        conversationState.value = conversationState.value.copy(
            rejectedPrompt = RejectedChatPrompt("r1", ChatPrompt("Original draft", emptyList())),
        )
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Original draft").assertDoesNotExist()
    }

    private fun readyConversation() = ChatUiState.Conversation(
        cwd = "/workspace",
        topBar = ChatTopBarState(title = UiText.Literal("Chat")),
        history = ChatHistoryState(isStarting = false),
        composer = ChatComposerState(inputEnabled = true, sendEnabled = true),
    )

    private fun mockChatModel(conversationState: MutableStateFlow<ChatUiState.Conversation>): ChatViewModel = mockk(relaxed = true) {
        every { state } returns conversationState
        every { consumeRejectedPrompt(any()) } answers {
            val id = firstArg<String>()
            val current = conversationState.value
            if (current.rejectedPrompt?.id == id) {
                conversationState.value = current.copy(rejectedPrompt = null)
                true
            } else {
                false
            }
        }
        coEvery { send(any()) } returns Result.Success(Unit)
    }
}
