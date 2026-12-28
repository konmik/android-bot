package com.zoffl.android.bot

import com.zoffl.android.bot.stateful.search.SearchPreferences

import com.zoffl.android.bot.util.Result

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.gateway.settings.BackupConnection
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.TestApp as App
import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import kotlin.math.abs
import android.graphics.Color

class NavigationAnimationTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun forwardAndBackMatchInLeftToRightLayout() = checkTransitions(LayoutDirection.Ltr)

    @Test
    fun forwardAndBackMatchInRightToLeftLayout() = checkTransitions(LayoutDirection.Rtl)

    private fun checkTransitions(direction: LayoutDirection) {
        val service = TestComponents(TestComponentState(searchSettings = fixtureSearch("fixture"), chat = ChatState.Ready(), providers = fixtureProvider(ProviderCatalog())))
        var catalog = ProviderCatalog()
        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides direction) {
                App(
                    components = service,
                    onSend = {},
                    loadProviders = loadProviders@{ Result.Success(catalog) },
                    loadBackup = loadBackup@{ Result.Success(BackupConnection()) },
                )
            }
        }
        val slideDirection = if (direction == LayoutDirection.Ltr) 1 else -1
        for ((action, title) in listOf(
            "Set up model" to "Providers and models",
            "Set up device control" to "Android debugging",
            "Set up screen unlock" to "Screen unlock",
        )) {
            compose.onNode(hasText(action) and hasClickAction()).performScrollTo()
            compose.waitForIdle()
            compose.mainClock.autoAdvance = false
            try {
                captureTransition("${direction.name}-$action-forward", title, slideDirection) {
                    compose.onNode(hasText(action) and hasClickAction()).performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
                }
                captureTransition("${direction.name}-$action-back", action, -slideDirection) {
                    compose.onNodeWithContentDescription("Back").performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
                }
            } finally { compose.mainClock.autoAdvance = true }
        }
        compose.runOnIdle {
            catalog = authenticatedModelCatalog()
            service.publishCatalog(catalog)
            service.update { it.copy(device = fixtureDevice(true), credentialStatus = storedScreenCredential()) }
        }
        compose.onNodeWithText("Open chat").assertExists()
        compose.mainClock.autoAdvance = false
        try {
            captureTransition("${direction.name}-chat-forward", "Chat", slideDirection) {
                compose.onNodeWithText("Open chat").performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
            }
            captureTransition("${direction.name}-chat-back", "Open chat", -slideDirection) {
                compose.onNodeWithContentDescription("Back").performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
            }
        } finally { compose.mainClock.autoAdvance = true }
        compose.onNodeWithContentDescription("Settings").performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
        compose.waitForIdle()
        compose.mainClock.autoAdvance = false
        try {
            captureTransition("${direction.name}-forward", "Android debugging", slideDirection) {
                compose.onNodeWithText("Device control").performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
            }
            compose.onNodeWithText("Android debugging").assertExists()
            captureTransition("${direction.name}-back", "Connection", -slideDirection) {
                compose.onNodeWithContentDescription("Back").performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
            }
            compose.onNodeWithText("Back up now").assertExists()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    private fun captureTransition(name: String, movingText: String, direction: Int, navigate: () -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val mode = InstrumentationRegistry.getArguments().getString("settingsAnimationMode")
        val directory = File(instrumentation.targetContext.filesDir, "settings-animation-baseline").apply { mkdirs() }
        val before = compose.onRoot().captureToImage().asAndroidBitmap()
        navigate()
        var pendingFrames = 0
        while (compose.onAllNodesWithText(movingText).fetchSemanticsNodes().isEmpty() && pendingFrames++ < 60) {
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
        }
        compose.onAllNodesWithText(movingText).onFirst().assertExists()
        compose.mainClock.advanceTimeByFrame()
        val start = compose.mainClock.currentTime
        val positions = mutableListOf<Rect>()
        val frames = listOf(0L, 48L, 96L, 160L, 240L, 400L).map { elapsed ->
            val remaining = start + elapsed - compose.mainClock.currentTime
            if (remaining > 0) compose.mainClock.advanceTimeBy(remaining, ignoreFrameDuration = true)
            compose.waitForIdle()
            val actual = compose.onRoot().captureToImage().asAndroidBitmap()
            positions.add(compose.onAllNodesWithText(movingText).onFirst().fetchSemanticsNode().boundsInRoot)
            val baseline = File(directory, "$name-$elapsed.png")
            if (mode == "record") {
                baseline.outputStream().use { assertTrue(actual.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                val decoded = checkNotNull(BitmapFactory.decodeFile(baseline.absolutePath))
                assertFrameMatches("PNG roundtrip at $name frame $elapsed", decoded, actual, directory, "$name-$elapsed-roundtrip")
                decoded.recycle()
            } else if (mode == "compare") {
                assertTrue("Missing animation baseline $baseline", baseline.isFile)
                val expected = checkNotNull(BitmapFactory.decodeFile(baseline.absolutePath))
                assertFrameMatches("Animation changed at $name frame $elapsed", expected, actual, directory, "$name-$elapsed")
                expected.recycle()
            }
            actual
        }
        assertFalse("Navigation did not change $name", before.sameAs(frames.last()))
        assertTrue("No intermediate animation frame observed for $name", frames.dropLast(1).any { !it.sameAs(frames.last()) })
        val movingPosition = positions[2]
        val finalPosition = positions.last()
        assertTrue("No horizontal slide for $name", direction * (movingPosition.left - finalPosition.left) > 1f)
        assertTrue("No fade for $name", contrast(frames[2], movingPosition) < contrast(frames.last(), finalPosition))
        before.recycle()
        frames.forEach(Bitmap::recycle)
    }

    private fun assertFrameMatches(label: String, expected: Bitmap, actual: Bitmap, directory: File, name: String) {
        val expectedPixels = pixels(expected)
        val actualPixels = pixels(actual)
        val dimensionsMatch = expected.width == actual.width && expected.height == actual.height
        val mismatchedPixels = expectedPixels.indices.count { it >= actualPixels.size || expectedPixels[it] != actualPixels[it] } +
            (actualPixels.size - expectedPixels.size).coerceAtLeast(0)
        if (!dimensionsMatch || mismatchedPixels != 0) {
            val output = File(directory, "$name-actual.png")
            output.outputStream().use { assertTrue(actual.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            throw AssertionError("$label. $mismatchedPixels pixels differ. " +
                "Expected ${expected.width}x${expected.height} ${expected.config} ${expected.colorSpace}. " +
                "Actual ${actual.width}x${actual.height} ${actual.config} ${actual.colorSpace}. Saved $output")
        }
    }

    private fun contrast(bitmap: Bitmap, bounds: Rect): Int {
        val background = bitmap.getPixel(0, 0)
        var maximum = 0
        for (y in bounds.top.toInt().coerceAtLeast(0) until bounds.bottom.toInt().coerceAtMost(bitmap.height)) {
            for (x in bounds.left.toInt().coerceAtLeast(0) until bounds.right.toInt().coerceAtMost(bitmap.width)) {
                val pixel = bitmap.getPixel(x, y)
                val distance = abs(Color.red(pixel) - Color.red(background)) +
                    abs(Color.green(pixel) - Color.green(background)) +
                    abs(Color.blue(pixel) - Color.blue(background))
                maximum = maxOf(maximum, distance)
            }
        }
        return maximum
    }

    private fun pixels(bitmap: Bitmap): IntArray {
        val values = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(values, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        return values
    }
}
