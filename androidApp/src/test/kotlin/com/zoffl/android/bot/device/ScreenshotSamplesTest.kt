package com.zoffl.android.bot.device

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.util.Base64
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import com.zoffl.android.bot.gateway.device.sampleScreenshot
import com.zoffl.android.bot.gateway.device.screenshotSamplesDiffer
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [37])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ScreenshotSamplesTest {
    @Test
    fun anAlreadySixtyFourPixelImagePreservesEveryOpaquePixel() = runTest {
        val pixels = IntArray(4096) { Color.rgb(it % 64 * 4, it / 64 * 4, it % 3 * 80) }
        assertArrayEquals(pixels, sampleScreenshot(png(64, 64, pixels), StandardTestDispatcher(testScheduler)).assertSuccess())
    }

    @Test
    fun aLargerImageIsReducedToASixtyFourBySixtyFourSample() = runTest {
        val pixels = IntArray(128 * 96) { index ->
            when {
                index / 128 < 48 && index % 128 < 64 -> Color.RED
                index / 128 < 48 -> Color.GREEN
                index % 128 < 64 -> Color.BLUE
                else -> Color.YELLOW
            }
        }
        val expected = IntArray(4096) { index ->
            when {
                index / 64 < 32 && index % 64 < 32 -> Color.RED
                index / 64 < 32 -> Color.GREEN
                index % 64 < 32 -> Color.BLUE
                else -> Color.YELLOW
            }
        }
        assertArrayEquals(expected, sampleScreenshot(png(128, 96, pixels), StandardTestDispatcher(testScheduler)).assertSuccess())
    }

    @Test
    fun aSmallerImageIsExpandedToTheSameSampleSize() = runTest {
        assertArrayEquals(IntArray(4096) { Color.RED }, sampleScreenshot(png(1, 1, intArrayOf(Color.RED)), StandardTestDispatcher(testScheduler)).assertSuccess())
    }

    @Test
    fun undecodableImageBytesReturnTheExistingScreenshotFailure() = runTest {
        val encoded = Base64.encodeToString("Not an image".toByteArray(), Base64.NO_WRAP)
        val error = sampleScreenshot(encoded, StandardTestDispatcher(testScheduler)).assertFailure()
        assertEquals("screenshot_failed", error.code)
        assertEquals("Unreadable screenshot", error.message)
    }

    @Test
    fun malformedBase64PreservesItsNativeFailureMessage() = runTest {
        val error = sampleScreenshot("a", StandardTestDispatcher(testScheduler)).assertFailure()
        assertEquals("screenshot_failed", error.code)
        assertEquals("bad base-64", error.message)
    }

    @Test
    fun alphaChangesDoNotCountAsVisibleRgbChanges() {
        val transparent = IntArray(4096) { Color.argb(0, 12, 34, 56) }
        val opaque = IntArray(4096) { Color.argb(255, 12, 34, 56) }
        assertFalse(screenshotSamplesDiffer(transparent, opaque))
    }

    @Test
    fun exactlyEightChangedPixelsRemainStableButNineDoNot() {
        val baseline = IntArray(4096) { Color.BLACK }
        val current = baseline.copyOf()
        repeat(8) { current[it] = Color.rgb(20, 20, 21) }
        assertFalse(screenshotSamplesDiffer(current, baseline))
        current[8] = Color.rgb(20, 20, 21)
        assertTrue(screenshotSamplesDiffer(current, baseline))
        assertTrue(screenshotSamplesDiffer(baseline, current))
    }

    @Test
    fun rgbDistanceMustExceedSixtyAcrossTheCombinedChannels() {
        val baseline = IntArray(4096) { Color.BLACK }
        val current = baseline.copyOf()
        repeat(9) { current[it] = Color.rgb(20, 20, 20) }
        assertFalse(screenshotSamplesDiffer(current, baseline))
        repeat(9) { current[it] = Color.rgb(20, 20, 21) }
        assertTrue(screenshotSamplesDiffer(current, baseline))
    }

    private fun png(width: Int, height: Int, pixels: IntArray): String {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            bitmap.setPixels(pixels, 0, width, 0, 0, width, height)
            val output = ByteArrayOutputStream()
            assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
            return Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP)
        } finally { bitmap.recycle() }
    }
}
