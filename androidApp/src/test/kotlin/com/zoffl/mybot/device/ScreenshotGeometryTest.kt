package com.zoffl.mybot.device

import org.junit.Assert.assertEquals
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.result.assertFailure
import org.junit.Test
import com.zoffl.mybot.gateway.device.ScreenshotFrames
import com.zoffl.mybot.gateway.device.ScreenshotGeometry

class ScreenshotGeometryTest {
    @Test
    fun imageSizePreservesOrientationAndNeverUpscales() {
        assertEquals(720 to 1600, ScreenshotGeometry.imageSize(1080, 2400))
        assertEquals(1600 to 720, ScreenshotGeometry.imageSize(2400, 1080))
        assertEquals(480 to 1001, ScreenshotGeometry.imageSize(480, 1001))
        assertEquals(720 to 1600, ScreenshotGeometry.imageSize(720, 1600))
        assertEquals(720 to 1599, ScreenshotGeometry.imageSize(1081, 2401))
    }

    @Test
    fun mappingUsesActualRoundedImageDimensionsAndRejectsEdges() {
        val frame = ScreenshotGeometry("a", 0, 0, 1081, 2401, 720, 1599)
        val point = frame.point(360f, 799.5f).assertSuccess()
        assertEquals(540.5f, point.first, 0.001f)
        assertEquals(1200.5f, point.second, 0.001f)
        frame.point(720f, 0f).assertFailure()
        frame.point(0f, -1f).assertFailure()
        frame.point(Float.NaN, 0f).assertFailure()
    }

    @Test
    fun missingIdUsesLatestCaptureForTheSameOwnerAndExplicitIdsStillSelectOlderCaptures() {
        val frames = ScreenshotFrames()
        val frame = ScreenshotGeometry("old", 0, 0, 1080, 2400, 720, 1600)
        frames.save("one", frame)
        frames.save("one", frame.copy(id = "latest", imageWidth = 360, imageHeight = 800))
        frames.save("two", frame.copy(id = "other", imageWidth = 540, imageHeight = 1200))
        assertEquals(300f to 600f, frames.point("one", null, 0, 0, 1080, 2400, 100f, 200f).assertSuccess())
        assertEquals(200f to 400f, frames.point("two", null, 0, 0, 1080, 2400, 100f, 200f).assertSuccess())
        assertEquals(150f to 300f, frames.point("one", "old", 0, 0, 1080, 2400, 100f, 200f).assertSuccess())
        assertEquals("stale_screenshot", frames.point("one", "missing", 0, 0, 1080, 2400, 100f, 200f).assertFailure().code)
    }

    @Test
    fun missingIdRequiresCaptureAfterReleaseOrGeometryChange() {
        val frames = ScreenshotFrames()
        val frame = ScreenshotGeometry("frame", 0, 0, 1080, 2400, 720, 1600)
        frames.save("one", frame)
        assertEquals("screenshot_required", frames.point("two", null, 0, 0, 1080, 2400, 0f, 0f).assertFailure().code)
        assertEquals("stale_screenshot", frames.point("one", null, 0, 1, 2400, 1080, 0f, 0f).assertFailure().code)
        assertEquals("screenshot_required", frames.point("one", null, 0, 0, 1080, 2400, 0f, 0f).assertFailure().code)
        frames.save("one", frame)
        frames.forget("one")
        assertEquals("screenshot_required", frames.point("one", null, 0, 0, 1080, 2400, 0f, 0f).assertFailure().code)
    }

    @Test
    fun frameIdsAreOwnerScopedAndInvalidAfterGeometryChangesOrRelease() {
        val frames = ScreenshotFrames()
        val frame = ScreenshotGeometry("a", 0, 0, 1080, 2400, 720, 1600)
        frames.save("one", frame)
        frames.save("one", frame.copy(id = "new"))
        assertEquals(150f to 300f, frames.point("one", "a", 0, 0, 1080, 2400, 100f, 200f).assertSuccess())
        frames.point("two", "a", 0, 0, 1080, 2400, 100f, 200f).assertFailure()
        frames.point("one", "a", 0, 1, 2400, 1080, 100f, 200f).assertFailure()
        frames.point("one", "new", 0, 0, 1080, 2400, 100f, 200f).assertFailure()
        frames.save("one", frame)
        frames.forget("one")
        frames.point("one", "a", 0, 0, 1080, 2400, 100f, 200f).assertFailure()
    }
}
