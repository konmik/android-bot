package com.zoffl.android.bot

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.android.bot.gateway.chat.ChatImage
import com.zoffl.android.bot.gateway.runtime.ChatContent
import com.zoffl.android.bot.gateway.runtime.ChatMessage
import com.zoffl.android.bot.gateway.runtime.ChatRole
import com.zoffl.android.bot.gateway.runtime.parseScreenshotSize
import com.zoffl.android.bot.gateway.runtime.parseToolCallDetails
import com.zoffl.android.bot.stateful.chat.ChatConversationData
import com.zoffl.android.bot.stateful.chat.ChatMessage
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.stateful.chat.withData
import com.zoffl.android.bot.ChatTestScreen as ChatScreen
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import androidx.compose.ui.test.hasContentDescription
import com.zoffl.android.bot.stateful.chat.data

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
        val screenshotOutput = """{"ok":true,"result":{"path":"/device-control/screenshots/screen.png","width":320,"height":640}}"""
        compose.setContent {
            ChatScreen(ChatState.Ready(ChatConversationData(messages = listOf(
                ChatMessage(ChatRole.User, "Check the device."),
                ChatMessage(ChatRole.Assistant, listOf(
                    parsedToolCall("screen", "bash", """{"command":"/opt/com.zoffl.android.bot/.agents/skills/device-control/scripts/control.mjs screenshot"}"""),
                    parsedToolCall("tap", "bash", """{"command":"/opt/com.zoffl.android.bot/.agents/skills/device-control/scripts/control.mjs tap 32 64"}"""),
                )),
                ChatMessage(ChatRole.Tool, listOf(ChatContent.Text(screenshotOutput), ChatContent.Image(image)), toolCallId = "screen", toolName = "bash", screenshotSize = parseScreenshotSize(screenshotOutput)),
                ChatMessage(ChatRole.Tool, listOf(ChatContent.Text("Click completed")), toolCallId = "tap", toolName = "bash"),
                ChatMessage(ChatRole.Assistant, "Settings is open."),
            ))), {}, projectName = "Personal")
        }
        waitForText("Screenshot")
        compose.onNodeWithText("Click completed").assertDoesNotExist()
        val title = compose.onNodeWithText("Personal").fetchSemanticsNode().boundsInRoot
        val input = compose.onNode(hasSetTextAction()).fetchSemanticsNode().boundsInRoot
        compose.onNodeWithText("Screenshot").performScrollTo().performClick()
        compose.onNodeWithText("Open screenshot").assertDoesNotExist()
        compose.onNodeWithContentDescription("Screenshot preview").performScrollTo().performClick()
        compose.waitUntil(10_000) {
            compose.onAllNodes(hasContentDescription("Device screenshot")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithContentDescription("Device screenshot").assertIsDisplayed()
        compose.onNodeWithText("Close preview").performClick()
        compose.onNodeWithText("Screenshot").performScrollTo().performClick()
        compose.onNodeWithText("Click at 32, 64").performScrollTo().performClick()
        compose.onNodeWithText("Click completed").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("View click").performScrollTo().performClick()
        compose.waitUntil(10_000) {
            compose.onAllNodes(hasContentDescription("Click location")).fetchSemanticsNodes().isNotEmpty()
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
    fun failedToolStaysNeutralUntilItsDetailsAreOpened() {
        compose.setContent {
            ChatScreen(ChatState.Ready(ChatConversationData(messages = listOf(
                ChatMessage(ChatRole.User, "Read the file."),
                ChatMessage(ChatRole.Assistant, listOf(ChatContent.ToolCall("read", "read", """{"path":"/project/notes.txt"}"""))),
                ChatMessage(ChatRole.Tool, listOf(ChatContent.Text("ENOENT: no such file or directory")), toolCallId = "read", toolName = "read", isError = true),
            ))), {})
        }
        waitForText("Read file")
        saveScreenshot("chat-tool-failure-collapsed.png")
        compose.onNodeWithText("Failed").assertDoesNotExist()
        compose.onNodeWithText("ENOENT: no such file or directory").assertDoesNotExist()
        compose.onNodeWithText("Read file").performClick()
        compose.onNodeWithText("Failed").assertIsDisplayed()
        compose.onNodeWithText("ENOENT: no such file or directory").performScrollTo().assertIsDisplayed()
        saveScreenshot("chat-tool-failure-expanded.png")
        compose.onNodeWithText("Read file").performScrollTo().performClick()
        compose.onNodeWithText("Failed").assertDoesNotExist()
        compose.onNodeWithText("ENOENT: no such file or directory").assertDoesNotExist()
    }

    @Test
    fun streamingToolBecomesFailedAndKeepsItsDetailsOpen() {
        val state = mutableStateOf<ChatState>(ChatState.Responding(ChatConversationData(messages = listOf(
            ChatMessage(ChatRole.User, "Read the protected file."),
            ChatMessage(ChatRole.Assistant, listOf(ChatContent.ToolCall("read", "read", """{"path":"/protected"}"""))),
        ))))
        compose.setContent { ChatScreen(state.value, {}) }
        waitForText("Read file")
        compose.onNodeWithText("Running").assertIsDisplayed()
        compose.onNodeWithText("Read file").performClick()
        compose.onNodeWithText("Arguments").assertIsDisplayed()
        compose.runOnIdle {
            state.value = ChatState.Ready(state.value.data.copy(messages = state.value.data.messages +
                ChatMessage(ChatRole.Tool, listOf(ChatContent.Text("Permission denied")), toolCallId = "read", toolName = "read", isError = true)))
        }
        waitForText("Failed")
        compose.onNodeWithText("Failed").assertIsDisplayed()
        compose.onNodeWithText("Permission denied").assertIsDisplayed()
        compose.onNodeWithText("Arguments").assertIsDisplayed()
    }

    @Test
    fun onlyConsecutiveCallsOfTheSameTypeShareAGroup() {
        compose.setContent {
            ChatScreen(ChatState.Ready(ChatConversationData(messages = listOf(
                ChatMessage(ChatRole.User, "Check the files."),
                ChatMessage(ChatRole.Assistant, listOf(
                    parsedToolCall("read-1", "read", """{"path":"/project/first.kt"}"""),
                    parsedToolCall("read-2", "read", """{"path":"/project/second.kt"}"""),
                    parsedToolCall("search", "grep", "search input"),
                    parsedToolCall("read-3", "read", """{"path":"/project/third.kt"}"""),
                    parsedToolCall("read-4", "read", """{"path":"/project/fourth.kt"}"""),
                )),
                ChatMessage(ChatRole.Tool, listOf(ChatContent.Text("First contents")), toolCallId = "read-1", toolName = "read"),
                ChatMessage(ChatRole.Tool, listOf(ChatContent.Text("Second contents")), toolCallId = "read-2", toolName = "read"),
            ))), {})
        }
        waitForText("Search files")
        compose.onAllNodesWithText("Read files").assertCountEquals(2)
        compose.onAllNodesWithText("2").assertCountEquals(2)
        compose.onNodeWithText("2 running").assertIsDisplayed()
        compose.onNodeWithText("First contents").assertDoesNotExist()
        saveScreenshot("chat-tool-groups.png")
        val reads = compose.onAllNodesWithText("Read files").fetchSemanticsNodes()
        val search = compose.onNodeWithText("Search files").fetchSemanticsNode()
        val card = reads[0].parent!!.boundsInRoot
        assertEquals(card.left, reads[0].boundsInRoot.left, 0.5f)
        assertEquals(card.right, reads[0].boundsInRoot.right, 0.5f)
        assertEquals(card.left, search.boundsInRoot.left, 0.5f)
        assertEquals(card.right, search.boundsInRoot.right, 0.5f)
        assertTrue(reads[0].boundsInRoot.top < search.boundsInRoot.top)
        assertTrue(search.boundsInRoot.top < reads[1].boundsInRoot.top)
        compose.onAllNodesWithText("Read files")[0].performClick()
        compose.onNodeWithText("Read file").assertDoesNotExist()
        compose.onNodeWithText("01").assertDoesNotExist()
        compose.onNodeWithText("02").assertDoesNotExist()
        compose.onNodeWithText("second.kt").assertIsDisplayed()
        val firstCall = compose.onNodeWithText("first.kt").fetchSemanticsNode().boundsInRoot
        assertEquals(card.left, firstCall.left, 0.5f)
        assertEquals(card.right, firstCall.right, 0.5f)
        assertTrue(compose.onNodeWithText("first.kt").fetchSemanticsNode().boundsInRoot.top <
            compose.onNodeWithText("second.kt").fetchSemanticsNode().boundsInRoot.top)
        saveScreenshot("chat-tool-groups-expanded.png")
        compose.onNodeWithText("first.kt").performClick()
        compose.onNodeWithText("""{"path":"/project/first.kt"}""").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("First contents").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Second contents").assertDoesNotExist()
        compose.onAllNodesWithText("Read files")[0].performScrollTo().performClick()
        compose.onAllNodesWithText("Read files").assertCountEquals(2)
        compose.onNodeWithText("First contents").assertDoesNotExist()
        compose.onAllNodesWithText("Read files")[1].performScrollTo().performClick()
        compose.onNodeWithText("04").assertDoesNotExist()
        compose.onNodeWithText("05").assertDoesNotExist()
        compose.onNodeWithText("third.kt").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("fourth.kt").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun botTextSeparatesGroupsOfTheSameType() {
        compose.setContent {
            ChatScreen(ChatState.Responding(ChatConversationData(messages = listOf(
                ChatMessage(ChatRole.User, "Check the files."),
                ChatMessage(ChatRole.Assistant, listOf(
                    ChatContent.ToolCall("read-1", "read", "first"),
                    ChatContent.ToolCall("read-2", "read", "second"),
                    ChatContent.Text("Now check the remaining files."),
                    ChatContent.ToolCall("read-3", "read", "third"),
                    ChatContent.ToolCall("read-4", "read", "fourth"),
                )),
            ))), {})
        }
        waitForText("Now check the remaining files.")
        compose.onAllNodesWithText("Read files").assertCountEquals(2)
        compose.onAllNodesWithText("2").assertCountEquals(2)
        val reads = compose.onAllNodesWithText("Read files").fetchSemanticsNodes()
        val message = compose.onNodeWithText("Now check the remaining files.").fetchSemanticsNode()
        assertTrue(reads[0].boundsInRoot.top < message.boundsInRoot.top)
        assertTrue(message.boundsInRoot.top < reads[1].boundsInRoot.top)
    }

    @Test
    fun openDetailsSurviveGroupingAppendingAndFailure() {
        val calls = ChatMessage(ChatRole.Assistant, listOf(
            ChatContent.ToolCall("read-1", "read", "first file"),
        ), id = "calls")
        val state = mutableStateOf<ChatState>(ChatState.Responding(ChatConversationData(messages = listOf(
            ChatMessage(ChatRole.User, "Read the files."), calls,
        ))))
        compose.setContent { ChatScreen(state.value, {}) }
        waitForText("Read file")
        compose.onNodeWithText("Read file").performClick()
        compose.onNodeWithText("first file").assertIsDisplayed()
        compose.runOnIdle {
            state.value = state.value.withData(state.value.data.copy(messages = listOf(
                state.value.data.messages.first(),
                calls.copy(content = calls.content + ChatContent.ToolCall("read-2", "read", "second file")),
                ChatMessage(ChatRole.Tool, listOf(ChatContent.Text("First contents")), toolCallId = "read-1", toolName = "read"),
            )))
        }
        waitForText("2")
        compose.onNodeWithText("first file").assertIsDisplayed()
        compose.onNodeWithText("First contents").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("1 running").assertIsDisplayed()
        compose.onAllNodesWithText("Running").assertCountEquals(1)
        compose.runOnIdle {
            state.value = ChatState.Ready(state.value.data.copy(messages = state.value.data.messages +
                ChatMessage(ChatRole.Tool, listOf(ChatContent.Text("Permission denied")), toolCallId = "read-2", toolName = "read", isError = true)))
        }
        waitForText("1 failed")
        compose.onNodeWithText("1 failed").assertIsDisplayed()
        compose.onNodeWithText("Failed").assertDoesNotExist()
        compose.onNodeWithText("First contents").assertIsDisplayed()
        compose.onNode(hasScrollToIndexAction()).performTouchInput { swipeUp() }
        compose.onAllNodesWithText("Read file")[0].performScrollTo().performClick()
        compose.onAllNodesWithText("Read file")[1].performScrollTo().performClick()
        compose.onNodeWithText("Failed").assertIsDisplayed()
        compose.onNodeWithText("Permission denied").performScrollTo().assertIsDisplayed()
        saveScreenshot("chat-tool-group-failure-expanded.png")
        compose.onNodeWithText("Read files").performScrollTo().performClick()
        compose.onNodeWithText("Read file").assertDoesNotExist()
        compose.onNodeWithText("1 failed").assertDoesNotExist()
        compose.onNodeWithText("Failed").assertDoesNotExist()
        saveScreenshot("chat-tool-group-failure-collapsed.png")
        compose.onNodeWithText("Read files").performClick()
        compose.onNodeWithText("Permission denied").performScrollTo().assertIsDisplayed()
        compose.runOnIdle {
            state.value = state.value.withData(state.value.data.copy(messages = state.value.data.messages.map {
                if (it.id == "calls") it.copy(content = it.content + ChatContent.ToolCall("read-3", "read", "third file")) else it
            }))
        }
        waitForText("3")
        compose.onNodeWithText("Permission denied").performScrollTo().assertIsDisplayed()
        compose.onAllNodesWithText("Read file").assertCountEquals(3)
    }

    private fun parsedToolCall(id: String, name: String, arguments: String): ChatContent.ToolCall =
        ChatContent.ToolCall(id, name, arguments, parseToolCallDetails(name, arguments))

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
