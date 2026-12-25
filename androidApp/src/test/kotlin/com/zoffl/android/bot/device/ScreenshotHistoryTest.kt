package com.zoffl.android.bot.device

import org.junit.Assert.assertEquals
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.result.assertFailure
import org.junit.Test
import com.zoffl.android.bot.gateway.device.ScreenshotFrames
import com.zoffl.android.bot.gateway.device.ScreenshotGeometry

class ScreenshotHistoryTest {
    private val frame = ScreenshotGeometry("frame", 0, 0, 1080, 2400, 720, 1600)

    @Test
    fun takingScreenshotsInAnotherConversationDoesNotInvalidateTheCurrentCapture() {
        val frames = ScreenshotFrames()
        frames.save("chat", frame)
        repeat(100) { frames.save("other-project", frame.copy(id = "other-$it")) }

        assertEquals(150f to 300f, frames.point("chat", "frame", 0, 0, 1080, 2400, 100f, 200f).assertSuccess())
    }

    @Test
    fun eachDisplayChangeInvalidatesOnlyItsOwner() {
        val changedGeometry = listOf(
            listOf(1, 0, 1080, 2400),
            listOf(0, 1, 1080, 2400),
            listOf(0, 0, 1081, 2400),
            listOf(0, 0, 1080, 2401),
        )
        for ((display, rotation, width, height) in changedGeometry) {
            val frames = ScreenshotFrames()
            frames.save("owner", frame)
            frames.save("owner", frame.copy(id = "second"))
            frames.save("other", frame)
            assertEquals("stale_screenshot", frames.point("owner", "frame", display, rotation, width, height, 0f, 0f).assertFailure().code)
            frames.point("owner", "second", 0, 0, 1080, 2400, 0f, 0f).assertFailure()
            assertEquals(0f to 0f, frames.point("other", "frame", 0, 0, 1080, 2400, 0f, 0f).assertSuccess())
        }
    }

    @Test
    fun invalidCoordinatesKeepFrameAvailableForRetry() {
        val frames = ScreenshotFrames()
        frames.save("owner", frame)
        val points = listOf(
            -1f to 0f, 0f to 1600f, Float.POSITIVE_INFINITY to 0f,
            0f to Float.NEGATIVE_INFINITY, 0f to Float.NaN,
        )
        for ((x, y) in points) {
            assertEquals("invalid_arguments", frames.point("owner", "frame", 0, 0, 1080, 2400, x, y).assertFailure().code)
        }
        assertEquals(0f to 0f, frames.point("owner", "frame", 0, 0, 1080, 2400, 0f, 0f).assertSuccess())
    }

    @Test
    fun forgettingOwnerAllowsNewFramesWithoutRemovingOtherOwners() {
        val frames = ScreenshotFrames()
        frames.save("owner", frame)
        frames.save("other", frame)
        frames.forget("missing")
        frames.forget("owner")
        frames.save("owner", frame.copy(id = "new"))
        frames.point("owner", "frame", 0, 0, 1080, 2400, 0f, 0f).assertFailure()
        assertEquals(0f to 0f, frames.point("owner", "new", 0, 0, 1080, 2400, 0f, 0f).assertSuccess())
        assertEquals(0f to 0f, frames.point("other", "frame", 0, 0, 1080, 2400, 0f, 0f).assertSuccess())
    }
}
