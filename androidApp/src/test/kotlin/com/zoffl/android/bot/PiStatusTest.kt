package com.zoffl.android.bot

import android.app.Application
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.junit.rules.RuleChain
import android.graphics.Bitmap
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.android.bot.gateway.runtime.ChatRole
import com.zoffl.android.bot.gateway.runtime.CompactionReason
import com.zoffl.android.bot.gateway.runtime.PiActivity
import com.zoffl.android.bot.gateway.runtime.PiSessionEvent
import com.zoffl.android.bot.gateway.runtime.SessionSnapshot
import com.zoffl.android.bot.gateway.runtime.ThinkingLevel
import com.zoffl.android.bot.gateway.settings.ModelRef
import com.zoffl.android.bot.stateful.chat.ChatConversationData
import com.zoffl.android.bot.stateful.chat.ChatMessage
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.stateful.chat.receive
import com.zoffl.android.bot.stateful.chat.withData
import com.zoffl.android.bot.util.UiText
import com.zoffl.android.bot.ChatTestScreen as ChatScreen
import org.junit.Rule
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import java.io.File
import com.zoffl.android.bot.stateful.chat.data

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h915dp-xxhdpi")
class PiStatusTest {
    private val compose = createComposeRule()
    @get:Rule val robolectricRules: RuleChain = robolectricComposeRules(compose)

    @Test
    fun chatHeaderFollowsTheModelAndEffortInPiSnapshots() {
        fun snapshot(modelId: String, name: String, effort: ThinkingLevel) = PiSessionEvent.Snapshot(
            SessionSnapshot(model = ModelRef("pi-provider", modelId), modelName = name, thinkingLevel = effort,
                activity = PiActivity.Idle, activityMessage = ""),
        )
        val state = mutableStateOf<ChatState>(ChatState.NotStarted())
        compose.setContent { ChatScreen(state.value, {}) }
        compose.onNodeWithText("Off").assertDoesNotExist()
        compose.runOnIdle { state.value = state.value.receive(snapshot("first-pi-model", "First Pi model", ThinkingLevel.High)) }
        compose.onNodeWithText("First Pi model").assertIsDisplayed()
        compose.onNodeWithText("High").assertIsDisplayed()
        compose.onNodeWithText("first-pi-model").assertDoesNotExist()
        compose.onNodeWithText("High effort").assertDoesNotExist()
        compose.runOnIdle { state.value = state.value.receive(snapshot("second-pi-model", "Second Pi model", ThinkingLevel.Off)) }
        compose.onNodeWithText("First Pi model").assertDoesNotExist()
        compose.onNodeWithText("High").assertDoesNotExist()
        compose.onNodeWithText("Second Pi model").assertIsDisplayed()
        compose.onNodeWithText("Off").assertIsDisplayed()
    }

    @Test
    fun retryDisplaysTheNativeMessageWithoutALocalCountdown() {
        val retry = PiActivity.Retrying(2, null, 1500)
        compose.setContent {
            ChatScreen(
                ChatState.Responding(ChatConversationData(activity = retry, activityMessage = "Retrying (attempt 2): service unavailable")),
                {},
            )
        }
        val status = compose.onNodeWithContentDescription("${BuildConfig.APP_NAME} status: Retrying (attempt 2): service unavailable")
        status.assertIsDisplayed()
        compose.mainClock.autoAdvance = false
        compose.mainClock.advanceTimeBy(5000)
        status.assertIsDisplayed()
        compose.mainClock.autoAdvance = true
    }

    @Test
    fun activityClassificationDoesNotInventANativeMessage() {
        compose.setContent {
            ChatScreen(
                ChatState.Responding(
                    ChatConversationData(
                        messages = listOf(ChatMessage(ChatRole.User, "Hello")),
                        activity = PiActivity.Working,
                        thinkingLevel = ThinkingLevel.High,
                    ),
                ),
                {},
            )
        }
        compose.onNodeWithTag("chat-working-status").assertDoesNotExist()
        compose.onAllNodes(SemanticsMatcher("a status description") { node ->
            node.config.getOrNull(SemanticsProperties.ContentDescription)?.any { it.startsWith("${BuildConfig.APP_NAME} status:") } == true
        }).assertCountEquals(0)
        compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)).assertCountEquals(0)
    }

    @Test
    fun deferredAndToolMessagesComeDirectlyFromPi() {
        val state = mutableStateOf<ChatState>(
            ChatState.Responding(ChatConversationData(activity = PiActivity.Working, activityMessage = "Waiting for deferred response...")),
        )
        compose.setContent { ChatScreen(state.value, {}) }
        compose.onNodeWithContentDescription("${BuildConfig.APP_NAME} status: Waiting for deferred response...").assertIsDisplayed()
        compose.runOnIdle { state.value = state.value.withData(state.value.data.copy(activityMessage = "Running bash...")) }
        compose.onNodeWithContentDescription("${BuildConfig.APP_NAME} status: Running bash...").assertIsDisplayed()
    }

    @Test
    fun workingStatusUsesAlignedLoadingPillAtNormalFontScale() {
        val message = "Working..."
        compose.setContent {
            ChatScreen(
                ChatState.Responding(ChatConversationData(agentBusy = true, activity = PiActivity.Working, activityMessage = message)),
                {},
            )
        }
        assertWorkingStatusPillAlignment(message)
    }

    private fun assertWorkingStatusPillAlignment(message: String) {
        compose.onNode(
            hasTestTag("chat-working-status") and hasAnyDescendant(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)),
        ).assertIsDisplayed()
        val indicator = compose.onNode(
            hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate) and hasAnyAncestor(hasTestTag("chat-working-status")),
        ).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val text = compose.onNode(
            hasText(message) and hasAnyAncestor(hasTestTag("chat-working-status")),
        ).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val attach = compose.onNodeWithContentDescription("Attach image").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val tolerance = with(compose.density) { 1.dp.toPx() }
        assertEquals(attach.center.y, indicator.center.y, tolerance)
        assertEquals(attach.center.y, text.center.y, tolerance)
        assertEquals(indicator.center.y, text.center.y, tolerance)
        assertTrue("Progress indicator must sit to the left of the status text", indicator.right < text.left)
    }

    @Test
    fun chatComposerShowsCompactionAndRemovesIdleStatus() {
        val state = mutableStateOf<ChatState>(ChatState.Ready(ChatConversationData(
            activity = PiActivity.Compacting(CompactionReason.Manual), activityMessage = "Compacting (manual)...")))
        compose.setContent { ChatScreen(state.value, {}) }
        compose.onNodeWithText("Chat").assertIsDisplayed()
        val titleBounds = compose.onNodeWithText("Chat").fetchSemanticsNode().boundsInRoot
        compose.onNodeWithContentDescription("${BuildConfig.APP_NAME} status: Compacting (manual)...").assertIsDisplayed()
        val statusBounds = compose.onNodeWithContentDescription("${BuildConfig.APP_NAME} status: Compacting (manual)...").fetchSemanticsNode().boundsInRoot
        val editorBounds = compose.onNode(hasSetTextAction()).fetchSemanticsNode().boundsInRoot
        val attachBounds = compose.onNodeWithContentDescription("Attach image").fetchSemanticsNode().boundsInRoot
        val dictationBounds = compose.onNodeWithContentDescription("Dictate").fetchSemanticsNode().boundsInRoot
        val sendBounds = compose.onNodeWithContentDescription("Send").fetchSemanticsNode().boundsInRoot
        assertTrue(statusBounds.top >= editorBounds.bottom)
        assertEquals(attachBounds.center.y, statusBounds.center.y, with(compose.density) { 1.dp.toPx() })
        assertTrue(statusBounds.right <= attachBounds.left && attachBounds.right <= dictationBounds.left && dictationBounds.right <= sendBounds.left)
        compose.onNodeWithText("Compacting (manual)...").assertIsDisplayed()
        compose.runOnIdle { state.value = state.value.withData(state.value.data.copy(activity = PiActivity.Idle, activityMessage = "")) }
        compose.onNodeWithContentDescription("${BuildConfig.APP_NAME} status: Compacting (manual)...").assertDoesNotExist()
        compose.onNodeWithText("Compacting (manual)...").assertDoesNotExist()
        assertEquals(attachBounds, compose.onNodeWithContentDescription("Attach image").fetchSemanticsNode().boundsInRoot)
        compose.onNodeWithText("Chat").assertIsDisplayed()
        assertEquals(titleBounds, compose.onNodeWithText("Chat").fetchSemanticsNode().boundsInRoot)
        compose.runOnIdle { state.value = state.value.withData(state.value.data.copy(activity = PiActivity.Working, activityMessage = "Working...")) }
        compose.onNodeWithText("Working").assertDoesNotExist()
        compose.onNodeWithContentDescription("${BuildConfig.APP_NAME} status: Working...").assertIsDisplayed()
        assertEquals(titleBounds, compose.onNodeWithText("Chat").fetchSemanticsNode().boundsInRoot)
    }

    @Test
    fun projectTopbarKeepsItsControlsWithOverflowStatus() {
        compose.setContent {
            ChatScreen(ChatState.Responding(ChatConversationData(activity = PiActivity.Compacting(CompactionReason.Overflow), activityMessage = "Compacting (overflow)...")), {},
                projectName = "A project with a long name")
        }
        compose.onNodeWithContentDescription("${BuildConfig.APP_NAME} status: Compacting (overflow)...").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").assertIsDisplayed()
        compose.onNodeWithText("New").assertDoesNotExist()
    }

    @Test
    fun activeStatusHasOneAccessibleLabelAcrossUpdatesAndNoneWhenIdle() {
        val state = mutableStateOf<ChatState>(ChatState.Responding(ChatConversationData(agentBusy = true)))
        compose.setContent { ChatScreen(state.value, {}) }
        for ((activity, message) in listOf(
            PiActivity.Working to "Working...",
            PiActivity.Waiting(2500) to "Waiting for deferred response...",
            PiActivity.RunningTool("a_tool_with_a_very_long_name") to "Running a_tool_with_a_very_long_name...",
            PiActivity.Compacting(CompactionReason.Manual) to "Compacting (manual)...",
            PiActivity.Retrying(2, null, 1500) to "Retrying (attempt 2): service unavailable",
            PiActivity.Retrying(2, null, 1500, CompactionReason.Threshold) to "Retrying threshold compaction (attempt 2)...",
        )) {
            compose.runOnIdle { state.value = state.value.withData(state.value.data.copy(activity = activity, activityMessage = message)) }
            val description = "${BuildConfig.APP_NAME} status: $message"
            compose.onAllNodes(hasText(message) or hasContentDescription(description)).assertCountEquals(1)
            compose.onAllNodes(hasText(message) or hasContentDescription(description), useUnmergedTree = true).assertCountEquals(1)
            val label = compose.onNodeWithText(message).assertIsDisplayed().fetchSemanticsNode()
            val status = compose.onNodeWithContentDescription(description).assertIsDisplayed().fetchSemanticsNode()
            assertEquals("The visible status and its description must be one accessible target", label.id, status.id)
        }
        compose.runOnIdle { state.value = ChatState.Ready(state.value.data.copy(agentBusy = false,
            activity = PiActivity.Idle, activityMessage = "")) }
        compose.onAllNodes(SemanticsMatcher("a status description") { node ->
            node.config.getOrNull(SemanticsProperties.ContentDescription)?.any { it.startsWith("${BuildConfig.APP_NAME} status:") } == true
        }).assertCountEquals(0)
    }

    @Test
    fun chatKeepsItsControlsAcrossPiStatuses() {
        val message = "Working..."
        val state = mutableStateOf<ChatState>(ChatState.Responding(ChatConversationData(agentBusy = true,
            activity = PiActivity.Working, activityMessage = message)))
        compose.setContent { ChatScreen(state.value, {}, projectName = "A project with a long name") }
        val title = compose.onNodeWithText("A project with a long name").fetchSemanticsNode().boundsInRoot
        val back = compose.onNodeWithContentDescription("Back").fetchSemanticsNode().boundsInRoot
        val action = compose.onNodeWithContentDescription("Stop").assertIsDisplayed().assertIsEnabled().fetchSemanticsNode().boundsInRoot
        val attach = compose.onNodeWithContentDescription("Attach image").fetchSemanticsNode().boundsInRoot
        compose.onNodeWithContentDescription("Clear").assertDoesNotExist()
        compose.onNodeWithText("Stop").assertDoesNotExist()
        compose.onNodeWithText("Clear").assertDoesNotExist()
        saveScreenshot("chat-controls-working.png")
        for ((activity, status) in listOf(
            PiActivity.Waiting(2500) to "Waiting for deferred response...",
            PiActivity.RunningTool("a_tool_with_a_very_long_name") to "Running a_tool_with_a_very_long_name...",
            PiActivity.Compacting(CompactionReason.Overflow) to "Compacting (overflow)...",
            PiActivity.Retrying(2, null, 1000, CompactionReason.Threshold) to "Retrying threshold compaction (attempt 2)...",
        )) {
            compose.runOnIdle { state.value = state.value.withData(state.value.data.copy(activity = activity, activityMessage = status)) }
            val statusBounds = compose.onNodeWithText(status).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertEquals(attach.center.y, statusBounds.center.y, with(compose.density) { 1.dp.toPx() })
            assertTrue("Status must leave Attach image reachable", statusBounds.right <= attach.left)
            assertEquals(title, compose.onNodeWithText("A project with a long name").fetchSemanticsNode().boundsInRoot)
            assertEquals(back, compose.onNodeWithContentDescription("Back").fetchSemanticsNode().boundsInRoot)
            assertEquals(action, compose.onNodeWithContentDescription("Stop").fetchSemanticsNode().boundsInRoot)
            compose.onNodeWithContentDescription("Clear").assertDoesNotExist()
        }
        compose.runOnIdle { state.value = ChatState.Responding(state.value.data, stopping = true) }
        compose.onNodeWithContentDescription("Stop").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Clear").assertDoesNotExist()
        compose.runOnIdle { state.value = ChatState.Ready(state.value.data.copy(agentBusy = false,
            activity = PiActivity.Idle, activityMessage = "")) }
        compose.onNodeWithContentDescription("Stop").assertDoesNotExist()
        assertEquals(action, compose.onNodeWithContentDescription("Clear").assertIsDisplayed().assertIsEnabled().fetchSemanticsNode().boundsInRoot)
        assertEquals(title, compose.onNodeWithText("A project with a long name").fetchSemanticsNode().boundsInRoot)
        compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.ContentDescription)).fetchSemanticsNodes().forEach { node ->
            assertTrue(node.config[SemanticsProperties.ContentDescription].none { it.startsWith("${BuildConfig.APP_NAME} status:") })
        }
        saveScreenshot("chat-controls-ready.png")
    }

    private fun saveScreenshot(name: String) {
        compose.waitForIdle()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val screenshot = instrumentation.uiAutomation.takeScreenshot() ?: return
        val output = File(instrumentation.targetContext.getExternalFilesDir(null), name)
        output.outputStream().use { assertTrue(screenshot.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    }

    @Test
    fun composerKeepsStatusTextAndActionVisibleAtLargeFontScale() {
        val message = "Running a_tool_with_a_very_long_name..."
        val state = mutableStateOf<ChatState>(ChatState.Responding(ChatConversationData(agentBusy = true,
            activity = PiActivity.RunningTool("a_tool_with_a_very_long_name"), activityMessage = message)))
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale = 2f)) {
                ChatScreen(state.value, {}, projectName = "A project with a long name")
            }
        }
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(message).assertIsDisplayed().performSemanticsAction(SemanticsActions.GetTextLayoutResult) { action ->
            assertTrue(action(layouts))
        }
        assertEquals(1, layouts.single().lineCount)
        assertTrue("The status line must fit its measured height", layouts.single().getLineBottom(0) <= layouts.single().size.height)
        val status = compose.onNodeWithText(message).fetchSemanticsNode().boundsInRoot
        val title = compose.onNodeWithText("A project with a long name").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val stop = compose.onNodeWithContentDescription("Stop").assertIsDisplayed().assertIsEnabled().fetchSemanticsNode().boundsInRoot
        val attach = compose.onNodeWithContentDescription("Attach image").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        compose.onNodeWithContentDescription("Back").assertIsDisplayed()
        compose.onNodeWithContentDescription("Clear").assertDoesNotExist()
        assertWorkingStatusPillAlignment(message)
        assertTrue("Status must leave Attach image reachable", status.right <= attach.left)
        saveScreenshot("chat-controls-large-font.png")
        compose.runOnIdle { state.value = ChatState.Ready(state.value.data.copy(agentBusy = false,
            activity = PiActivity.Idle, activityMessage = "")) }
        compose.onNodeWithText(message).assertDoesNotExist()
        compose.onNodeWithContentDescription("Stop").assertDoesNotExist()
        assertEquals(title, compose.onNodeWithText("A project with a long name").fetchSemanticsNode().boundsInRoot)
        assertEquals(stop, compose.onNodeWithContentDescription("Clear").assertIsDisplayed().assertIsEnabled().fetchSemanticsNode().boundsInRoot)
    }

    @Test
    fun startupShowsProgressOverHistoryUntilReady() {
        val state = mutableStateOf<ChatState>(ChatState.Starting())
        compose.setContent { ChatScreen(state.value, {}) }
        val title = compose.onNodeWithText("Chat").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)).assertCountEquals(1)
        compose.onNodeWithContentDescription("${BuildConfig.APP_NAME} status: Loading").assertDoesNotExist()
        compose.runOnIdle { state.value = ChatState.Ready() }
        compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)).assertCountEquals(0)
        compose.onAllNodes(isHeading())[0].assertIsDisplayed()
        assertEquals(title, compose.onNodeWithText("Chat").fetchSemanticsNode().boundsInRoot)
    }

    @Test
    fun loadingOlderHistoryShowsProgressAndKeepsMessagesOnFailure() {
        val state = mutableStateOf<ChatState>(ChatState.Ready(ChatConversationData(
            messages = listOf(ChatMessage(ChatRole.User, "Existing message")),
            hasOlderMessages = true,
            loadingHistory = true,
        )))
        compose.setContent { ChatScreen(state.value, {}) }
        compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)).assertCountEquals(1)
        compose.onNodeWithText("Existing message").assertIsDisplayed()
        compose.onNodeWithContentDescription("${BuildConfig.APP_NAME} status: Loading").assertDoesNotExist()
        compose.runOnIdle { state.value = state.value.withData(state.value.data.copy(loadingHistory = false, historyError = UiText.Literal("Could not load history"))) }
        compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)).assertCountEquals(0)
        compose.onNodeWithText("Existing message").assertIsDisplayed()
        compose.onNodeWithText("Could not load history").assertIsDisplayed()
        compose.onNodeWithText("Retry").assertDoesNotExist()
    }

    @Test
    fun loadingKeepsWorkingAndRetryStatusUntilTheyFinish() {
        val retry = PiActivity.Retrying(2, 3, 5000)
        val state = mutableStateOf<ChatState>(ChatState.Starting(ChatConversationData(
            activity = PiActivity.Working, activityMessage = "Working...")))
        compose.setContent { ChatScreen(state.value, {}) }
        compose.onNodeWithContentDescription("${BuildConfig.APP_NAME} status: Working...").assertIsDisplayed()
        compose.onNodeWithContentDescription("${BuildConfig.APP_NAME} status: Loading").assertDoesNotExist()
        compose.runOnIdle { state.value = state.value.withData(state.value.data.copy(activity = retry, activityMessage = "Retrying (attempt 2): native error")) }
        compose.onNodeWithContentDescription("${BuildConfig.APP_NAME} status: Retrying (attempt 2): native error").assertIsDisplayed()
        compose.runOnIdle { state.value = state.value.withData(state.value.data.copy(activity = PiActivity.Idle, activityMessage = "")) }
        compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)).assertCountEquals(1)
    }
}
