package com.zoffl.mybot

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.espresso.Espresso.pressBack
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.gateway.chat.ChatImage
import com.zoffl.mybot.gateway.chat.ChatImageLoader
import com.zoffl.mybot.gateway.runtime.parseScreenshotSize
import com.zoffl.mybot.gateway.runtime.parseToolCallDetails
import com.zoffl.mybot.stateful.chat.ChatTool
import com.zoffl.mybot.stateful.chat.ChatToolStatus
import com.zoffl.mybot.ui.chat.LocalChatImageLoader
import com.zoffl.mybot.ui.chat.ToolTimeline
import com.zoffl.mybot.ui.chat.toolTimeline
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.io.File
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.koin.mp.KoinPlatform

class ToolTimelineDetailsTest {
    @get:Rule
    val compose = createComposeRule()
    private val imageFiles = mutableListOf<File>()

    @After
    fun removeImages() {
        imageFiles.forEach { it.delete() }
    }

    @Composable
    private fun TestToolTimeline(tools: List<ChatTool>, precedingScreenshotTool: ChatTool?) {
        val loader = remember { KoinPlatform.getKoin().get<ChatImageLoader>().imageLoader() }
        val timeline = remember(tools, precedingScreenshotTool) {
            toolTimeline(tools.map(::parsedTool), precedingScreenshotTool?.let(::parsedTool))
        }
        CompositionLocalProvider(LocalChatImageLoader provides loader) {
            ToolTimeline(timeline)
        }
    }

    private fun parsedTool(tool: ChatTool): ChatTool {
        val arguments = runCatching { Json.parseToJsonElement(tool.arguments) as? JsonObject }.getOrNull()
        return tool.copy(
            details = parseToolCallDetails(tool.name, arguments),
            screenshotSize = parseScreenshotSize(tool.output),
        )
    }

    @Test
    fun appLookupShowsItsTextDetailsWithoutAScreenshotStep() {
        val output = """{"apps":[]}"""
        compose.setContent {
            MaterialTheme {
                TestToolTimeline(listOf(ChatTool("apps", "phone", """{"apps":{"query":"Settings"}}""", output,
                    status = ChatToolStatus.Complete)), null)
            }
        }
        compose.onNodeWithText("Find apps").assertIsDisplayed()
        compose.onNodeWithText("Screenshot").assertDoesNotExist()
        compose.onNodeWithText("Find apps").performClick()
        compose.onNodeWithText(output).assertIsDisplayed()
    }

    @Test
    fun groupedCommandsShowTheirPathsCommandsAndSearchPatterns() {
        val cases = listOf(
            GroupedCommandCase("bash", """{"command":"pwd"}""", "Run commands", "pwd"),
            GroupedCommandCase("read", """{"path":"/repo/Readme.md"}""", "Read files", "Readme.md"),
            GroupedCommandCase("write", """{"path":"C:\\repo\\report.md"}""", "Write files", "report.md"),
            GroupedCommandCase("edit", """{"path":"/repo/Screen.kt"}""", "Edit files", "Screen.kt"),
            GroupedCommandCase("find", """{"pattern":"*.kt"}""", "Find files", "*.kt"),
            GroupedCommandCase("grep", """{"pattern":"pending work"}""", "Search files", "pending work"),
            GroupedCommandCase("ls", """{"path":"/repo/src"}""", "List files", "/repo/src"),
        )
        val tools = mutableStateOf(emptyList<ChatTool>())
        compose.setContent {
            MaterialTheme {
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    TestToolTimeline(tools.value, null)
                }
            }
        }
        for ((index, item) in cases.withIndex()) {
            compose.runOnIdle {
                tools.value = listOf(
                    ChatTool("first-$index", item.name, item.arguments, "Result details", status = ChatToolStatus.Complete),
                    ChatTool("second-$index", item.name, "{}", status = ChatToolStatus.Complete),
                )
            }
            compose.onNodeWithText(item.groupLabel).performScrollTo().performClick()
            compose.onNodeWithText(item.callLabel).performScrollTo().assertIsDisplayed()
            compose.onNodeWithText(item.callLabel).performClick()
            compose.onNodeWithText(item.arguments).performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Result details").performScrollTo().assertIsDisplayed()
            compose.onAllNodesWithText("Done").assertCountEquals(3)
        }
    }

    @Test
    fun streamedCommandLabelsUpdateWithoutLosingExpandedDetails() {
        val cases = listOf(
            GroupedCommandCase("bash", """{"command":"pwd"}""", "Run commands", "pwd"),
            GroupedCommandCase("find", """{"pattern":"*.kt"}""", "Find files", "*.kt"),
            GroupedCommandCase("grep", """{"pattern":"pending"}""", "Search files", "pending"),
            GroupedCommandCase("ls", """{"path":"/repo/src"}""", "List files", "/repo/src"),
        )
        val labels = listOf("Run command", "Find files", "Search files", "List files")
        val tools = mutableStateOf(emptyList<ChatTool>())
        compose.setContent {
            MaterialTheme {
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    TestToolTimeline(tools.value, null)
                }
            }
        }
        for ((index, item) in cases.withIndex()) {
            val partial = "{}"
            compose.runOnIdle {
                tools.value = listOf(
                    ChatTool("streaming-$index", item.name, partial),
                    ChatTool("finished-$index", item.name, "{}", status = ChatToolStatus.Complete),
                )
            }
            compose.onNodeWithText(item.groupLabel).performScrollTo().performClick()
            compose.onAllNodesWithText(labels[index])[if (labels[index] == item.groupLabel) 1 else 0]
                .performScrollTo().performClick()
            compose.onNodeWithText(partial).performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("1 running").performScrollTo().assertIsDisplayed()
            compose.runOnIdle {
                tools.value = listOf(
                    tools.value.first().copy(arguments = item.arguments, output = "", status = ChatToolStatus.Complete),
                    tools.value.last(),
                )
            }
            compose.onNodeWithText(item.callLabel).performScrollTo().assertIsDisplayed()
            compose.onNodeWithText(item.arguments).performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Output").assertDoesNotExist()
            compose.onNodeWithText("1 running").assertDoesNotExist()
            compose.onAllNodesWithText("Done").assertCountEquals(3)
        }
    }

    @Test
    fun incompleteArgumentsKeepTheActionLabelAndRemainAvailableAsDetails() {
        val arguments = listOf("", "{\"path\":", "[]", "{}", """{"path":" "}""")
        val tools = mutableStateOf(emptyList<ChatTool>())
        compose.setContent {
            MaterialTheme {
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    TestToolTimeline(tools.value, null)
                }
            }
        }
        for ((index, value) in arguments.withIndex()) {
            compose.runOnIdle {
                tools.value = listOf(
                    ChatTool("partial-$index", "read", value),
                    ChatTool("other-$index", "read", "{}", status = ChatToolStatus.Complete),
                )
            }
            compose.onNodeWithText("Read files").performScrollTo().performClick()
            compose.onAllNodesWithText("Read file").assertCountEquals(2)
            compose.onAllNodesWithText("Read file")[0].performScrollTo().performClick()
            if (value.isEmpty()) {
                compose.onNodeWithText("Arguments").assertDoesNotExist()
            } else {
                compose.onNodeWithText("Arguments").performScrollTo().assertIsDisplayed()
                compose.onNodeWithText(value).performScrollTo().assertIsDisplayed()
            }
            compose.onNodeWithText("Output").assertDoesNotExist()
            compose.onNodeWithText("1 running").performScrollTo().assertIsDisplayed()
        }
    }

    @Test
    fun unfamiliarToolsKeepTheirNamesAndRawFailureDetails() {
        compose.setContent {
            MaterialTheme {
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    TestToolTimeline(listOf(
                        ChatTool("browser-1", "browser", """{"url":"https://example.com"}""", "Connection refused", status = ChatToolStatus.Failed),
                        ChatTool("browser-2", "browser", "{}", status = ChatToolStatus.Complete),
                        ChatTool("unnamed", "", "", status = ChatToolStatus.Complete),
                    ), null)
                }
            }
        }
        compose.onNodeWithText("1 failed").assertDoesNotExist()
        compose.onNodeWithText("Failed").assertDoesNotExist()
        compose.onNodeWithText("Connection refused").assertDoesNotExist()
        compose.onNodeWithText("browser").performScrollTo().performClick()
        compose.onAllNodesWithText("browser").assertCountEquals(3)
        compose.onNodeWithText("1 failed").assertIsDisplayed()
        compose.onNodeWithText("Failed").assertDoesNotExist()
        compose.onAllNodesWithText("browser")[1].performScrollTo().performClick()
        compose.onNodeWithText("Failed").assertIsDisplayed()
        compose.onNodeWithText("Connection refused").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("""{"url":"https://example.com"}""").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("1 failed").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Tool").performScrollTo().assertIsDisplayed()
        compose.onAllNodesWithText("browser")[0].performScrollTo().performClick()
        compose.onNodeWithText("1 failed").assertDoesNotExist()
        compose.onNodeWithText("Failed").assertDoesNotExist()
        compose.onNodeWithText("Connection refused").assertDoesNotExist()
    }

    @Test
    fun runningCallsRemainVisibleAlongsideCollapsedFailures() {
        val tools = mutableStateOf(listOf(
            ChatTool("failed", "bash", """{"command":"first"}""", "Permission denied", status = ChatToolStatus.Failed),
            ChatTool("running", "bash", """{"command":"second"}"""),
        ))
        compose.setContent {
            MaterialTheme {
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    TestToolTimeline(tools.value, null)
                }
            }
        }
        compose.onNodeWithText("1 running").assertIsDisplayed()
        compose.onNodeWithText("1 failed").assertDoesNotExist()
        compose.onNodeWithText("Permission denied").assertDoesNotExist()
        compose.onNodeWithText("Run commands").performClick()
        compose.onNodeWithText("Running").assertIsDisplayed()
        compose.onNodeWithText("Failed").assertDoesNotExist()
        compose.onNodeWithText("first").performClick()
        compose.onNodeWithText("Failed").assertIsDisplayed()
        compose.onNodeWithText("Permission denied").assertIsDisplayed()
        compose.runOnIdle {
            tools.value = listOf(tools.value.first(), tools.value.last().copy(status = ChatToolStatus.Complete))
        }
        compose.onNodeWithText("1 running").assertDoesNotExist()
        compose.onNodeWithText("1 failed").assertIsDisplayed()
    }

    @Test
    fun phoneActionsHaveReadableLabelsAndKeepTheirDetailsWhenTheyComplete() {
        val arguments = """{"actions":[{"command":"tap"},{"command":"long-press"},{"command":"swipe"},{"command":"type","value":"hello"},{"command":"editor-action"},{"command":"press","action":"HOME"},{"command":"intent"},{"command":"wait"},{"command":"unknown"}],"screenshot":false}"""
        val tool = mutableStateOf(ChatTool("phone", "phone", arguments))
        compose.setContent {
            MaterialTheme {
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    TestToolTimeline(listOf(tool.value), null)
                }
            }
        }
        for (label in listOf("Click", "Long press", "Swipe", "Type text", "Keyboard action", "Press HOME", "Open app", "Wait", "Phone action")) {
            compose.onNodeWithText(label).performScrollTo().assertIsDisplayed()
        }
        compose.onNodeWithText("Screenshot").assertDoesNotExist()
        compose.onAllNodesWithText("Running").assertCountEquals(9)
        compose.onNodeWithText("Type text").performScrollTo().performClick()
        compose.onNodeWithText(arguments).performScrollTo().assertIsDisplayed()
        compose.runOnIdle { tool.value = tool.value.copy(output = "Actions completed", status = ChatToolStatus.Complete) }
        compose.onNodeWithText("Actions completed").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Arguments").performScrollTo().assertIsDisplayed()
        compose.onAllNodesWithText("Done").assertCountEquals(9)
    }

    @Test
    fun phoneCallsWithoutActionsRespectTheScreenshotRequest() {
        val cases = listOf(
            """{"actions":[],"screenshot":false}""" to "Phone",
            """{"actions":[null],"screenshot":false}""" to "Phone",
            "[]" to "phone",
            """{"screenshot":true}""" to "Screenshot",
        )
        val tools = mutableStateOf(emptyList<ChatTool>())
        compose.setContent {
            MaterialTheme {
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    TestToolTimeline(tools.value, null)
                }
            }
        }
        for ((index, item) in cases.withIndex()) {
            compose.runOnIdle { tools.value = listOf(ChatTool("empty-$index", "phone", item.first, status = ChatToolStatus.Complete)) }
            compose.onNodeWithText(item.second).performScrollTo().performClick()
            compose.onNodeWithText(item.first).performScrollTo().assertIsDisplayed()
            compose.onAllNodesWithText("Done").assertCountEquals(1)
            compose.onNodeWithText("Open screenshot").assertDoesNotExist()
        }
    }

    @Test
    fun clickPreviewsOnlyMarkLocationsWithCompleteScreenshotCoordinates() {
        val image = image()
        val cases = listOf(
            ClickPreviewCase("located", """{"actions":[{"command":"tap","x":8,"y":16}],"screenshot":false}""", """{"results":[{"command":"screenshot","result":{"width":80,"height":160}}]}""", "Click at 8, 16", true),
            ClickPreviewCase("selector", """{"actions":[{"command":"tap","label":"Settings"}],"screenshot":false}""", """{"results":[{"command":"screenshot","result":{"width":80,"height":160}}]}""", "Click", false),
            ClickPreviewCase("pending", """{"actions":[{"command":"tap","x":8,"y":16}],"screenshot":false}""", null, "Click at 8, 16", false),
            ClickPreviewCase("incomplete", """{"actions":[{"command":"tap","x":8,"y":16}],"screenshot":false}""", """{"results":[{"command":"screenshot","result":{"width":80}}]}""", "Click at 8, 16", false),
            ClickPreviewCase("invalid-size", """{"actions":[{"command":"tap","x":8,"y":16}],"screenshot":false}""", """{"results":[{"command":"screenshot","result":{"width":0,"height":160}}]}""", "Click at 8, 16", false),
        )
        val selected = mutableStateOf(cases.first())
        compose.setContent {
            MaterialTheme {
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    val item = selected.value
                    TestToolTimeline(
                        listOf(ChatTool(item.id, "phone", item.arguments, status = ChatToolStatus.Complete)),
                        ChatTool("previous", "phone", "{}", item.output, listOf(image), ChatToolStatus.Complete),
                    )
                }
            }
        }
        for (item in cases) {
            compose.runOnIdle { selected.value = item }
            compose.onNodeWithText(item.label).performScrollTo().performClick()
            compose.onNodeWithText("View click").performScrollTo().performClick()
            waitForScreenshot()
            if (item.marked) compose.onNodeWithContentDescription("Click location").assertIsDisplayed()
            else compose.onNodeWithContentDescription("Click location").assertDoesNotExist()
            compose.onNodeWithText("Close preview").performClick()
        }
    }

    @Test
    fun commandAttachmentsOpenTheirFullPreview() {
        val image = image()
        compose.setContent {
            MaterialTheme {
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    TestToolTimeline(listOf(ChatTool("preview", "bash", "", "Created preview", listOf(image), ChatToolStatus.Complete)), null)
                }
            }
        }
        compose.onNodeWithText("Run command").performClick()
        compose.onNodeWithText("Arguments").assertDoesNotExist()
        compose.onNodeWithText("Created preview").performScrollTo().assertIsDisplayed()
        compose.waitUntil(5_000) {
            compose.onAllNodesWithContentDescription("Attached image").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithContentDescription("Attached image").performScrollTo().performClick()
        waitForScreenshot()
        compose.onNodeWithContentDescription("Click location").assertDoesNotExist()
        pressBack()
        compose.onNodeWithText("Close preview").assertDoesNotExist()
        compose.onNodeWithContentDescription("Attached image").performScrollTo().performClick()
        waitForScreenshot()
        compose.onNodeWithText("Close preview").performClick()
    }

    @Test
    fun unavailableAttachmentShowsLoadError() {
        val image = ChatImage("/sessions/missing-${System.nanoTime()}/attachments/image.png", "image/png")
        compose.setContent {
            MaterialTheme {
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    TestToolTimeline(listOf(ChatTool("missing-image", "bash", "", null, listOf(image), ChatToolStatus.Complete)), null)
                }
            }
        }

        compose.onNodeWithText("Run command").performClick()
        compose.waitUntil(5_000) {
            compose.onAllNodesWithText("Could not load image.").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Could not load image.").performScrollTo().assertIsDisplayed()
        compose.onNodeWithContentDescription("Attached image").assertDoesNotExist()
    }

    @Test
    fun groupedPhoneStepsShowTheirActionTypeAndKeepEachCallsDetails() {
        val cases = listOf(
            Triple("""{"screenshot":true}""", "Screenshots", "Screenshot"),
            Triple("""{"actions":[{"command":"tap"}],"screenshot":false}""", "Clicks", "Click"),
            Triple("""{"actions":[{"command":"wait"}],"screenshot":false}""", "Phone actions", "Wait"),
        )
        val tools = mutableStateOf(emptyList<ChatTool>())
        compose.setContent {
            MaterialTheme {
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    TestToolTimeline(tools.value, null)
                }
            }
        }
        for ((index, item) in cases.withIndex()) {
            val (arguments, groupLabel, callLabel) = item
            compose.runOnIdle {
                tools.value = listOf(
                    ChatTool("phone-first-$index", "phone", arguments, "First call completed", status = ChatToolStatus.Complete),
                    ChatTool("phone-second-$index", "phone", arguments, "Second call completed", status = ChatToolStatus.Complete),
                )
            }
            compose.onNodeWithText(groupLabel).performScrollTo().assertIsDisplayed()
            compose.onAllNodesWithText(callLabel).assertCountEquals(0)
            compose.onNodeWithText("2").assertIsDisplayed()
            compose.onNodeWithText(groupLabel).performClick()
            compose.onAllNodesWithText(callLabel).assertCountEquals(2)
            compose.onAllNodesWithText("Done").assertCountEquals(3)
            compose.onAllNodesWithText(callLabel)[0].performScrollTo().performClick()
            compose.onNodeWithText(arguments).performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("First call completed").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Second call completed").assertDoesNotExist()
            compose.onNodeWithText(groupLabel).performScrollTo().performClick()
            compose.onNodeWithText("First call completed").assertDoesNotExist()
            compose.onAllNodesWithText(callLabel).assertCountEquals(0)
        }
    }

    private fun image(): ChatImage {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = File(context.filesDir, "linux/data/sessions").apply { mkdirs() }
        val file = File.createTempFile("tool-timeline-", ".png", directory)
        imageFiles.add(file)
        val bitmap = Bitmap.createBitmap(80, 160, Bitmap.Config.ARGB_8888)
        file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        bitmap.recycle()
        return ChatImage("/sessions/${file.name}", "image/png")
    }

    private fun waitForScreenshot() {
        compose.waitUntil(5_000) {
            compose.onAllNodesWithContentDescription("Device screenshot").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithContentDescription("Device screenshot").assertIsDisplayed()
    }

    private data class GroupedCommandCase(val name: String, val arguments: String, val groupLabel: String, val callLabel: String)
    private data class ClickPreviewCase(val id: String, val arguments: String, val output: String?, val label: String, val marked: Boolean)
}
