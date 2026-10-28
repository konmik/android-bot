package com.zoffl.mybot

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ChatState
import com.zoffl.mybot.settings.BackupConnection
import com.zoffl.mybot.settings.ProviderCatalog
import com.zoffl.mybot.ui.App
import com.zoffl.mybot.ui.AppState
import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class SettingsAnimationTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun forwardAndBackMatchInLeftToRightLayout() = checkTransitions(LayoutDirection.Ltr)

    @Test
    fun forwardAndBackMatchInRightToLeftLayout() = checkTransitions(LayoutDirection.Rtl)

    private fun checkTransitions(direction: LayoutDirection) {
        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides direction) {
                App(
                    appStateService = rememberAppState(AppState(chat = ChatState(phase = ChatPhase.Ready))),
                    onSend = {},
                    loadProviders = { ProviderCatalog() },
                    loadBackup = { BackupConnection() },
                )
            }
        }
        compose.onNodeWithContentDescription("Settings").performSemanticsAction(SemanticsActions.OnClick) { it() }
        compose.waitForIdle()
        compose.mainClock.autoAdvance = false
        try {
            captureTransition("${direction.name}-forward") {
                compose.onNodeWithText("Device control").performSemanticsAction(SemanticsActions.OnClick) { it() }
            }
            compose.onNodeWithText("Android debugging").assertExists()
            captureTransition("${direction.name}-back") {
                compose.onNodeWithContentDescription("Back").performSemanticsAction(SemanticsActions.OnClick) { it() }
            }
            compose.onNodeWithText("Back up now").assertExists()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    private fun captureTransition(name: String, navigate: () -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val mode = InstrumentationRegistry.getArguments().getString("settingsAnimationMode")
        val directory = File(instrumentation.targetContext.filesDir, "settings-animation-baseline").apply { mkdirs() }
        val before = compose.onRoot().captureToImage().asAndroidBitmap()
        navigate()
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeByFrame()
        val start = compose.mainClock.currentTime
        val frames = listOf(0L, 48L, 96L, 160L, 240L, 400L).map { elapsed ->
            val remaining = start + elapsed - compose.mainClock.currentTime
            if (remaining > 0) compose.mainClock.advanceTimeBy(remaining, ignoreFrameDuration = true)
            compose.waitForIdle()
            val actual = compose.onRoot().captureToImage().asAndroidBitmap()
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

    private fun pixels(bitmap: Bitmap): IntArray {
        val values = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(values, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        return values
    }
}
