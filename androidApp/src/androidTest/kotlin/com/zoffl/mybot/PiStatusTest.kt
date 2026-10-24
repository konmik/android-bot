package com.zoffl.mybot

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsProperties
import com.zoffl.mybot.chat.ChatMessage
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ChatRole
import com.zoffl.mybot.chat.ChatState
import com.zoffl.mybot.chat.CompactionReason
import com.zoffl.mybot.chat.PiActivity
import com.zoffl.mybot.chat.ThinkingLevel
import com.zoffl.mybot.ui.chat.ChatScreen
import com.zoffl.mybot.ui.chat.PiStatus
import org.junit.Rule
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

class PiStatusTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun nativeFramesAdvanceEveryEightyMillisecondsWithoutChangingTheStatusDescription() {
        compose.mainClock.autoAdvance = false
        compose.setContent { PiStatus(PiActivity.Working, ThinkingLevel.High, dark = true) }
        val status = compose.onNodeWithContentDescription("Pi status: Working")
        fun renderedDots(): Int {
            val pixels = status.captureToImage().toPixelMap()
            var dots = 0
            for (y in 0 until pixels.height) for (x in 0 until pixels.width) {
                val pixel = pixels[x, y]
                if (kotlin.math.abs(pixel.red - 151f / 255) < 0.04f &&
                    kotlin.math.abs(pixel.green - 118f / 255) < 0.04f &&
                    kotlin.math.abs(pixel.blue - 229f / 255) < 0.04f) {
                    val column = if (x < pixels.width / 2) 0 else 1
                    val row = y * 3 / pixels.height
                    dots = dots or (1 shl (column * 3 + row))
                }
            }
            return dots
        }
        val nativeFrames = listOf(11, 25, 57, 56, 60, 52, 38, 39, 7, 15)
        assertEquals("The first native frame must be visible", nativeFrames.first(), renderedDots())
        compose.mainClock.advanceTimeBy(64)
        assertEquals("The frame must remain visible before 80 ms", nativeFrames.first(), renderedDots())
        compose.mainClock.advanceTimeBy(16)
        compose.mainClock.advanceTimeByFrame()
        for (frame in 1 until nativeFrames.size) {
            assertEquals("Native frame $frame must render its dots in place", nativeFrames[frame], renderedDots())
            status.assertIsDisplayed()
            compose.mainClock.advanceTimeBy(80)
        }
        assertEquals("The animation must repeat its first frame", nativeFrames.first(), renderedDots())
    }

    @Test
    fun rightColumnStaysInPlaceWhenTheLeftDotsDisappear() {
        compose.mainClock.autoAdvance = false
        compose.setContent { PiStatus(PiActivity.Working, ThinkingLevel.High, dark = true) }
        compose.mainClock.advanceTimeBy(160)
        compose.mainClock.advanceTimeByFrame()
        val status = compose.onNodeWithContentDescription("Pi status: Working")
        fun rightmostDot(): Float {
            val pixels = status.captureToImage().toPixelMap()
            var rightmost = -1
            for (y in 0 until pixels.height) for (x in 0 until pixels.width) {
                val pixel = pixels[x, y]
                if (kotlin.math.abs(pixel.red - 151f / 255) < 0.04f &&
                    kotlin.math.abs(pixel.green - 118f / 255) < 0.04f &&
                    kotlin.math.abs(pixel.blue - 229f / 255) < 0.04f) rightmost = maxOf(rightmost, x)
            }
            assertTrue("The spinner must have visible dots", rightmost >= 0)
            return status.fetchSemanticsNode().boundsInRoot.left + rightmost
        }
        val before = rightmostDot()
        compose.mainClock.advanceTimeBy(80)
        assertEquals("The right column must stay fixed between frames", before, rightmostDot())
    }

    @Test
    fun retryWithoutANativeLimitDoesNotInventATotal() {
        compose.mainClock.autoAdvance = false
        val retry = PiActivity.Retrying(2, null, 1500, TestTimeSource().markNow())
        compose.setContent { PiStatus(retry, ThinkingLevel.Off) }
        compose.onNodeWithContentDescription("Pi status: Retrying (2) in 2s...").assertIsDisplayed()
        compose.onNodeWithContentDescription("Pi status: Retrying (2/0) in 2s...").assertDoesNotExist()
    }

    @Test
    fun retryCountsDownOnceASecondAndStopsAtZero() {
        compose.mainClock.autoAdvance = false
        val time = TestTimeSource()
        val retry = PiActivity.Retrying(2, 3, 1500, time.markNow())
        compose.setContent { PiStatus(retry, ThinkingLevel.Off) }
        compose.onNodeWithContentDescription("Pi status: Retrying (2/3) in 2s...").assertIsDisplayed()
        time += 1.seconds
        compose.mainClock.advanceTimeBy(1000)
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithContentDescription("Pi status: Retrying (2/3) in 1s...").assertIsDisplayed()
        time += 2.seconds
        compose.mainClock.advanceTimeBy(2000)
        compose.onNodeWithContentDescription("Pi status: Retrying (2/3) in 0s...").assertIsDisplayed()
    }

    @Test
    fun recreatingRetryStatusKeepsTheElapsedCountdown() {
        compose.mainClock.autoAdvance = false
        val time = TestTimeSource()
        val retry = PiActivity.Retrying(2, 3, 5000, time.markNow())
        val visible = mutableStateOf(true)
        compose.setContent {
            if (visible.value) PiStatus(retry, ThinkingLevel.Off)
        }
        compose.onNodeWithContentDescription("Pi status: Retrying (2/3) in 5s...").assertIsDisplayed()
        compose.runOnIdle { visible.value = false }
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithContentDescription("Pi status: Retrying (2/3) in 5s...").assertDoesNotExist()
        time += 3.seconds
        compose.runOnIdle { visible.value = true }
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithContentDescription("Pi status: Retrying (2/3) in 2s...").assertIsDisplayed()
        time += 2.seconds
        compose.mainClock.advanceTimeBy(1000)
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithContentDescription("Pi status: Retrying (2/3) in 0s...").assertIsDisplayed()
    }

    @Test
    fun chatTopbarShowsCompactionAndRemovesIdleStatus() {
        val activity = mutableStateOf<PiActivity>(PiActivity.Compacting(CompactionReason.Manual))
        compose.setContent { ChatScreen(ChatState(phase = ChatPhase.Ready, activity = activity.value), {}) }
        compose.onNodeWithText("Chat").assertIsDisplayed()
        val titleBounds = compose.onNodeWithText("Chat").fetchSemanticsNode().boundsInRoot
        compose.onNodeWithContentDescription("Pi status: Compacting context...").assertIsDisplayed()
        val iconBounds = compose.onNodeWithContentDescription("Pi status: Compacting context...").fetchSemanticsNode().boundsInRoot
        assertTrue(iconBounds.left >= titleBounds.right)
        compose.onNodeWithText("Compacting context...").assertDoesNotExist()
        compose.runOnIdle { activity.value = PiActivity.Idle }
        compose.onNodeWithContentDescription("Pi status: Compacting context...").assertDoesNotExist()
        compose.onNodeWithText("Chat").assertIsDisplayed()
        assertEquals(titleBounds, compose.onNodeWithText("Chat").fetchSemanticsNode().boundsInRoot)
        compose.runOnIdle { activity.value = PiActivity.Working }
        compose.onNodeWithText("Working").assertDoesNotExist()
        compose.onNodeWithContentDescription("Pi status: Working").assertIsDisplayed()
        assertEquals(titleBounds, compose.onNodeWithText("Chat").fetchSemanticsNode().boundsInRoot)
    }

    @Test
    fun projectTopbarKeepsItsControlsWithOverflowStatus() {
        compose.setContent {
            ChatScreen(ChatState(phase = ChatPhase.Responding, activity = PiActivity.Compacting(CompactionReason.Overflow)), {},
                projectName = "A project with a long name")
        }
        compose.onNodeWithContentDescription("Pi status: Context overflow detected, Auto-compacting...").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").assertIsDisplayed()
        compose.onNodeWithText("New").assertIsDisplayed()
    }

    @Test
    fun startupShowsLoadingOnlyInTheTopbarUntilReady() {
        val phase = mutableStateOf(ChatPhase.Starting)
        compose.setContent { ChatScreen(ChatState(phase = phase.value), {}) }
        val title = compose.onNodeWithText("Chat").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val status = compose.onNodeWithContentDescription("Pi status: Loading").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue("Loading must appear to the right of the title", status.left >= title.right)
        compose.onNodeWithText("Start a conversation").assertIsDisplayed()
        compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)).assertCountEquals(0)
        compose.runOnIdle { phase.value = ChatPhase.Ready }
        compose.onNodeWithContentDescription("Pi status: Loading").assertDoesNotExist()
        assertEquals(title, compose.onNodeWithText("Chat").fetchSemanticsNode().boundsInRoot)
    }

    @Test
    fun loadingOlderHistoryUsesTopbarAndKeepsMessagesAndRetry() {
        val state = mutableStateOf(ChatState(
            phase = ChatPhase.Ready,
            messages = listOf(ChatMessage(ChatRole.User, "Existing message")),
            hasOlderMessages = true,
            loadingHistory = true,
        ))
        var retries = 0
        compose.setContent { ChatScreen(state.value, {}, onLoadOlder = { retries++ }) }
        compose.onNodeWithContentDescription("Pi status: Loading").assertIsDisplayed()
        compose.onNodeWithText("Existing message").assertIsDisplayed()
        compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)).assertCountEquals(0)
        compose.runOnIdle { state.value = state.value.copy(loadingHistory = false, historyError = "Could not load history") }
        compose.onNodeWithContentDescription("Pi status: Loading").assertDoesNotExist()
        compose.onNodeWithText("Existing message").assertIsDisplayed()
        compose.onNodeWithText("Could not load history").assertIsDisplayed()
        compose.onNodeWithText("Retry").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(1, retries) }
    }

    @Test
    fun loadingKeepsWorkingAndRetryStatusUntilTheyFinish() {
        val retry = PiActivity.Retrying(2, 3, 5000, TestTimeSource().markNow())
        val activity = mutableStateOf<PiActivity>(PiActivity.Working)
        compose.setContent { ChatScreen(ChatState(phase = ChatPhase.Starting, activity = activity.value), {}) }
        compose.onNodeWithContentDescription("Pi status: Working").assertIsDisplayed()
        compose.onNodeWithContentDescription("Pi status: Loading").assertDoesNotExist()
        compose.runOnIdle { activity.value = retry }
        compose.onNodeWithContentDescription("Pi status: Retrying (2/3) in 5s...").assertIsDisplayed()
        compose.runOnIdle { activity.value = PiActivity.Idle }
        compose.onNodeWithContentDescription("Pi status: Loading").assertIsDisplayed()
    }
}
