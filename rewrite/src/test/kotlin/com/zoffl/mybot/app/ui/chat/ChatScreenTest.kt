package com.zoffl.mybot.app.ui.chat

import android.app.Application
import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.zoffl.mybot.app.gateway.pi.PiMessage
import com.zoffl.mybot.app.gateway.pi.PiMessagePart
import com.zoffl.mybot.app.gateway.pi.PiMessageRole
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
@Config(sdk = [34], qualifiers = "w411dp-h915dp", application = Application::class)
class ChatScreenTest {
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
    fun rendersUserAssistantAndNamedToolResultMessages() {
        val messages = listOf(
            PiMessage(
                role = PiMessageRole.User,
                parts = listOf(PiMessagePart.Text("Hello Pi")),
            ),
            PiMessage(
                role = PiMessageRole.Assistant,
                parts = listOf(PiMessagePart.ToolCall("bash"), PiMessagePart.Image),
                errorMessage = "Assistant warning",
            ),
            PiMessage(
                role = PiMessageRole.ToolResult("bash"),
                parts = listOf(PiMessagePart.Text("done")),
            ),
        )

        renderMessages(messages)

        composeRule.onNodeWithText("You").assertIsDisplayed()
        composeRule.onNodeWithText("Hello Pi").assertIsDisplayed()
        composeRule.onNodeWithText("Pi").assertIsDisplayed()
        composeRule.onNodeWithText("Tool call bash\nImage").assertIsDisplayed()
        composeRule.onNodeWithText("Assistant warning").assertIsDisplayed()
        composeRule.onNodeWithText("bash").assertIsDisplayed()
        composeRule.onNodeWithText("done").assertIsDisplayed()
    }

    @Test
    fun rendersUnnamedToolResultSystemOtherAndErrorOnlyMessages() {
        val messages = listOf(
            PiMessage(
                role = PiMessageRole.ToolResult(null),
                parts = listOf(PiMessagePart.Text("tool output")),
            ),
            PiMessage(
                role = PiMessageRole.System,
                parts = listOf(PiMessagePart.Text("system notice")),
            ),
            PiMessage(
                role = PiMessageRole.Other,
                parts = emptyList(),
                errorMessage = "Only error",
            ),
        )

        renderMessages(messages)

        composeRule.onNodeWithText("Tool").assertIsDisplayed()
        composeRule.onNodeWithText("tool output").assertIsDisplayed()
        composeRule.onNodeWithText("system notice").assertIsDisplayed()
        composeRule.onNodeWithText("Only error").assertIsDisplayed()
    }

    private fun renderMessages(messages: List<PiMessage>) {
        val state = MutableStateFlow<ChatState>(
            ChatState.Ready(
                transcript = ChatTranscriptState.Messages(messages),
                errorBanner = null,
                composer = ChatComposerState(
                    canSend = true,
                    runningPromptId = null,
                    canStop = false,
                    promptOutcome = ChatPromptOutcome.Pending,
                ),
            ),
        )
        val viewModel = mockk<ChatViewModel> {
            every { this@mockk.state } returns state
        }
        composeRule.setContent {
            MaterialTheme {
                ChatScreen(
                    destination = ChatDestination("demo"),
                    onBack = {},
                    viewModel = viewModel,
                )
            }
        }
    }
}
