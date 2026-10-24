package com.zoffl.mybot

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.chat.ChatContent
import com.zoffl.mybot.chat.ChatImage
import com.zoffl.mybot.chat.ChatMessage
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ChatRole
import com.zoffl.mybot.chat.ChatState
import com.zoffl.mybot.ui.chat.ChatScreen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File

class ToolTimelineTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun collapsedTimelineOpensScreenshotsAndShowsClickOnThePreviousScreen() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val image = ChatImage("/sessions/timeline-test/attachments/screen.png", "image/png")
        val file = File(context.filesDir, "linux/data${image.path}")
        file.parentFile!!.mkdirs()
        val bitmap = Bitmap.createBitmap(320, 640, Bitmap.Config.ARGB_8888)
        Canvas(bitmap).apply {
            drawColor(Color.WHITE)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.DKGRAY; textSize = 24f }
            drawText("Settings", 24f, 60f, paint)
            paint.textSize = 16f
            drawText("Network & internet", 24f, 130f, paint)
            drawText("Connected devices", 24f, 200f, paint)
        }
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        val screenshotOutput = """{"results":[{"command":"screenshot","result":{"width":320,"height":640}}]}"""
        compose.setContent {
            ChatScreen(ChatState(phase = ChatPhase.Ready, messages = listOf(
                ChatMessage(ChatRole.User, "Check the device."),
                ChatMessage(ChatRole.Assistant, listOf(
                    ChatContent.ToolCall("screen", "phone", """{"screenshot":true}"""),
                    ChatContent.ToolCall("tap", "phone", """{"actions":[{"command":"tap","x":32,"y":64}],"screenshot":false}"""),
                )),
                ChatMessage(ChatRole.Tool, listOf(ChatContent.Text(screenshotOutput), ChatContent.Image(image)), toolCallId = "screen", toolName = "phone"),
                ChatMessage(ChatRole.Tool, listOf(ChatContent.Text("Click completed")), toolCallId = "tap", toolName = "phone"),
                ChatMessage(ChatRole.Assistant, "Settings is open."),
            )), {}, projectName = "Personal")
        }
        waitForText("Screenshot")
        compose.onNodeWithText("Click completed").assertDoesNotExist()
        val title = compose.onNodeWithText("Personal").fetchSemanticsNode().boundsInRoot
        val input = compose.onNode(hasSetTextAction()).fetchSemanticsNode().boundsInRoot
        compose.onNodeWithText("Screenshot").performScrollTo().performClick()
        compose.onNodeWithText("Open screenshot").performScrollTo().performClick()
        compose.waitUntil(10_000) {
            compose.onAllNodes(androidx.compose.ui.test.hasContentDescription("Device screenshot")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithContentDescription("Device screenshot").assertIsDisplayed()
        compose.onNodeWithText("Close preview").performClick()
        compose.onNodeWithText("Screenshot").performScrollTo().performClick()
        compose.onNodeWithText("Click at 32, 64").performScrollTo().performClick()
        compose.onNodeWithText("Click completed").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("View click").performScrollTo().performClick()
        compose.waitUntil(10_000) {
            compose.onAllNodes(androidx.compose.ui.test.hasContentDescription("Click location")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithContentDescription("Click location").assertIsDisplayed()
        compose.onNodeWithText("Close preview").performClick()
        assertEquals(title, compose.onNodeWithText("Personal").fetchSemanticsNode().boundsInRoot)
        assertEquals(input, compose.onNode(hasSetTextAction()).fetchSemanticsNode().boundsInRoot)
        compose.onNodeWithText("Click at 32, 64").performScrollTo().performClick()
        compose.onNodeWithText("Settings is open.").performScrollTo().assertIsDisplayed()
        saveScreenshot("chat-timeline.png")
    }

    @Test
    fun streamingToolBecomesFailedAndKeepsItsDetailsOpen() {
        val state = mutableStateOf(ChatState(phase = ChatPhase.Responding, messages = listOf(
            ChatMessage(ChatRole.User, "Read the protected file."),
            ChatMessage(ChatRole.Assistant, listOf(ChatContent.ToolCall("read", "read", """{"path":"/protected"}"""))),
        )))
        compose.setContent { ChatScreen(state.value, {}) }
        waitForText("Read file")
        compose.onNodeWithText("Running").assertIsDisplayed()
        compose.onNodeWithText("Read file").performClick()
        compose.onNodeWithText("Arguments").assertIsDisplayed()
        compose.runOnIdle {
            state.value = state.value.copy(phase = ChatPhase.Ready, messages = state.value.messages +
                ChatMessage(ChatRole.Tool, listOf(ChatContent.Text("Permission denied")), toolCallId = "read", toolName = "read", isError = true))
        }
        waitForText("Failed")
        compose.onNodeWithText("Failed").assertIsDisplayed()
        compose.onNodeWithText("Permission denied").assertIsDisplayed()
        compose.onNodeWithText("Arguments").assertIsDisplayed()
    }

    private fun waitForText(text: String) {
        compose.waitUntil(10_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun saveScreenshot(name: String) {
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val output = File(instrumentation.targetContext.getExternalFilesDir(null), name)
        output.outputStream().use { assertTrue(instrumentation.uiAutomation.takeScreenshot().compress(Bitmap.CompressFormat.PNG, 100, it)) }
    }
}
