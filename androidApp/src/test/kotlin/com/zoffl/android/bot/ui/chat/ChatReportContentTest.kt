package com.zoffl.android.bot.ui.chat

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.zoffl.android.bot.analytics.AiReportReason
import com.zoffl.android.bot.analytics.CoreAppEvent
import com.zoffl.android.bot.analytics.FirebaseEvent
import com.zoffl.android.bot.analytics.toFirebaseEvent
import com.zoffl.android.bot.util.UiText
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class ChatReportContentTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun aiContentReportedMapsToFirebaseEvent() {
        assertEquals(
            FirebaseEvent("ai_content_reported", mapOf("reason" to "misleading")),
            toFirebaseEvent(CoreAppEvent.AiContentReported(AiReportReason.Misleading)),
        )
    }

    @Test
    fun reportButtonIsHiddenWithoutAssistantMessages() {
        val model = mockk<ChatViewModel>(relaxed = true)
        composeRule.setContent {
            MaterialTheme {
                ChatContent(state = conversation(hasAssistantMessages = false), chatModel = model)
            }
        }
        composeRule.onNodeWithContentDescription("Report AI content").assertDoesNotExist()
    }

    @Test
    fun reportDialogSubmitsSelectedReasonAndShowsConfirmation() {
        val model = mockk<ChatViewModel>(relaxed = true)
        composeRule.setContent {
            MaterialTheme {
                ChatContent(state = conversation(hasAssistantMessages = true), chatModel = model)
            }
        }
        composeRule.onNodeWithContentDescription("Report AI content").performClick()
        composeRule.onNodeWithText("Hate speech or harassment").performClick()
        composeRule.onNodeWithText("Report").performClick()

        verify(exactly = 1) { model.reportAiContent(AiReportReason.Hate) }
        composeRule.onNodeWithText("Report submitted.").assertIsDisplayed()
        composeRule.onNodeWithText("OK").performClick()
        composeRule.onNodeWithText("Report submitted.").assertDoesNotExist()
    }

    private fun conversation(hasAssistantMessages: Boolean) = ChatUiState.Conversation(
        cwd = "/workspace",
        topBar = ChatTopBarState(
            title = UiText.Literal("Chat"),
            hasAssistantMessages = hasAssistantMessages,
        ),
        history = ChatHistoryState(isStarting = false),
        composer = ChatComposerState(inputEnabled = true, sendEnabled = true),
    )
}
