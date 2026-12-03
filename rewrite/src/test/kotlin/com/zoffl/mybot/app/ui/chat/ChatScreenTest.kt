package com.zoffl.mybot.app.ui.chat

import android.app.Application
import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import com.zoffl.mybot.app.gateway.pi.PiMessage
import com.zoffl.mybot.app.gateway.pi.PiMessagePart
import com.zoffl.mybot.app.gateway.pi.PiMessageRole
import com.zoffl.mybot.app.util.Result
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import org.junit.Assert.assertEquals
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

    @Test
    fun submitsDraftAndRestoresItWhenMatchingPromptFailsOrDisconnects() {
        val state = MutableStateFlow<ChatState>(readyState())
        val firstSubmit = MutableStateFlow<Result<String, String>?>(null)
        val secondSubmit = MutableStateFlow<Result<String, String>?>(null)
        val submissions = ArrayDeque(listOf(firstSubmit, secondSubmit))
        val viewModel = mockViewModel(state, onSubmit = { submissions.removeFirst().filterNotNull().first() })

        renderScreen(viewModel)

        composeRule.onNodeWithText("Send").assertIsNotEnabled()
        composeRule.onNodeWithText("Message").performTextInput("   ")
        composeRule.onNodeWithText("Send").assertIsNotEnabled()

        composeRule.onNodeWithText("Message").performTextReplacement("Hello world")
        composeRule.onNodeWithText("Send").assertIsEnabled().performClick()
        composeRule.onNodeWithText("Send").assertIsNotEnabled()

        firstSubmit.value = Result.Success("p-1")
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Hello world").assertDoesNotExist()
        composeRule.onNodeWithText("Send").assertIsNotEnabled()

        state.value = readyState(promptOutcome = ChatPromptOutcome.Finished(promptId = "other", failed = true))
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Hello world").assertDoesNotExist()

        state.value = readyState(promptOutcome = ChatPromptOutcome.Finished(promptId = "p-1", failed = true))
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Message").assertTextContains("Hello world")

        state.value = readyState(promptOutcome = ChatPromptOutcome.Pending)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Send").assertIsEnabled().performClick()
        secondSubmit.value = Result.Success("p-2")
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Hello world").assertDoesNotExist()

        state.value = readyState(canSend = false, promptOutcome = ChatPromptOutcome.Disconnected)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Message").assertTextContains("Hello world")
        composeRule.onNodeWithText("Send").assertIsNotEnabled()
    }

    @Test
    fun keepsDraftClearedAfterSuccessfulPromptAndRespectsUserEdits() {
        val state = MutableStateFlow<ChatState>(readyState())
        val promptIds = ArrayDeque(listOf("p-1", "p-2"))
        val viewModel = mockViewModel(state, onSubmit = { Result.Success(promptIds.removeFirst()) })

        renderScreen(viewModel)

        composeRule.onNodeWithText("Message").performTextInput("First prompt")
        composeRule.onNodeWithText("Send").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("First prompt").assertDoesNotExist()

        state.value = readyState(promptOutcome = ChatPromptOutcome.Finished(promptId = "p-1", failed = false))
        composeRule.waitForIdle()
        state.value = readyState(promptOutcome = ChatPromptOutcome.Disconnected)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("First prompt").assertDoesNotExist()

        state.value = readyState(promptOutcome = ChatPromptOutcome.Pending)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Message").performTextInput("Second prompt")
        composeRule.onNodeWithText("Send").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Message").performTextInput("New text")
        state.value = readyState(promptOutcome = ChatPromptOutcome.Finished(promptId = "p-2", failed = true))
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Message").assertTextContains("New text")
    }

    @Test
    fun preservesDraftWhenSubmitFailsOrUserEditsWhileSending() {
        val state = MutableStateFlow<ChatState>(readyState())
        val failedSubmit = MutableStateFlow<Result<String, String>?>(null)
        val editedSubmit = MutableStateFlow<Result<String, String>?>(null)
        val submissions = ArrayDeque(listOf(failedSubmit, editedSubmit))
        val viewModel = mockViewModel(state, onSubmit = { submissions.removeFirst().filterNotNull().first() })

        renderScreen(viewModel)

        composeRule.onNodeWithText("Message").performTextInput("Fail me")
        composeRule.onNodeWithText("Send").performClick()
        failedSubmit.value = Result.Failure("Rejected")
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Message").assertTextContains("Fail me")

        composeRule.onNodeWithText("Message").performTextClearance()
        composeRule.onNodeWithText("Message").performTextInput("Original")
        composeRule.onNodeWithText("Send").performClick()
        composeRule.onNodeWithText("Message").performTextReplacement("Edited")
        editedSubmit.value = Result.Success("p-3")
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Message").assertTextContains("Edited")
    }

    @Test
    fun stopsRunningPromptAndTracksStopAvailability() {
        val state = MutableStateFlow<ChatState>(
            readyState(canSend = false, runningPromptId = "p-run", canStop = true),
        )
        val stopResult = MutableStateFlow<Result<Unit, String>?>(null)
        val viewModel = mockViewModel(state, onStop = { stopResult.filterNotNull().first() })

        renderScreen(viewModel)

        composeRule.onNodeWithText("Stop").assertIsDisplayed().assertIsEnabled().performClick()
        composeRule.onNodeWithText("Stop").assertIsNotEnabled()

        stopResult.value = Result.Success(Unit)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Stop").assertIsEnabled()
        coVerify(exactly = 1) { viewModel.stopPrompt("p-run") }

        state.value = readyState(canSend = false, runningPromptId = "p-run", canStop = false)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Stop").assertIsNotEnabled()

        state.value = readyState(canSend = true, runningPromptId = null, canStop = false)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Stop").assertDoesNotExist()
    }

    @Test
    fun rendersLoadingUnavailableErrorBannerAndBackNavigation() {
        val state = MutableStateFlow<ChatState>(ChatState.Loading)
        var backClicks = 0

        renderScreen(mockViewModel(state), onBack = { backClicks += 1 })

        composeRule.onNodeWithText("demo").assertIsDisplayed()
        composeRule.onNodeWithText("Send").assertDoesNotExist()
        composeRule.onNodeWithText("Back").performClick()
        assertEquals(1, backClicks)

        state.value = ChatState.Unavailable("Session unavailable")
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Session unavailable").assertIsDisplayed()
        composeRule.onNodeWithText("Send").assertDoesNotExist()

        state.value = readyState(errorBanner = "Host disconnected")
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Host disconnected").assertIsDisplayed()
        composeRule.onNodeWithText("Send").assertIsDisplayed()
    }

    private fun renderMessages(messages: List<PiMessage>) {
        val state = MutableStateFlow<ChatState>(readyState(transcript = ChatTranscriptState.Messages(messages)))
        renderScreen(mockViewModel(state))
    }

    private fun readyState(
        transcript: ChatTranscriptState = ChatTranscriptState.Empty,
        errorBanner: String? = null,
        canSend: Boolean = true,
        runningPromptId: String? = null,
        canStop: Boolean = false,
        promptOutcome: ChatPromptOutcome = ChatPromptOutcome.Pending,
    ) = ChatState.Ready(
        transcript = transcript,
        errorBanner = errorBanner,
        composer = ChatComposerState(
            canSend = canSend,
            runningPromptId = runningPromptId,
            canStop = canStop,
            promptOutcome = promptOutcome,
        ),
    )

    private fun mockViewModel(
        state: MutableStateFlow<ChatState>,
        onSubmit: suspend (String) -> Result<String, String> = { Result.Success("p-default") },
        onStop: suspend (String) -> Result<Unit, String> = { Result.Success(Unit) },
    ): ChatViewModel = mockk {
        every { this@mockk.state } returns state
        coEvery { submitPrompt(any()) } coAnswers { onSubmit(firstArg()) }
        coEvery { stopPrompt(any()) } coAnswers { onStop(firstArg()) }
    }

    private fun renderScreen(
        viewModel: ChatViewModel,
        onBack: () -> Unit = {},
    ) {
        composeRule.setContent {
            MaterialTheme {
                ChatScreen(
                    destination = ChatDestination("demo"),
                    onBack = onBack,
                    viewModel = viewModel,
                )
            }
        }
    }
}
