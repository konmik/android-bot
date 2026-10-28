package com.zoffl.mybot.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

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
        val point = frame.point(360f, 799.5f)
        assertEquals(540.5f, point.first, 0.001f)
        assertEquals(1200.5f, point.second, 0.001f)
        assertThrows(DeviceFailure::class.java) { frame.point(720f, 0f) }
        assertThrows(DeviceFailure::class.java) { frame.point(0f, -1f) }
        assertThrows(DeviceFailure::class.java) { frame.point(Float.NaN, 0f) }
    }

    @Test
    fun missingIdUsesLatestCaptureForTheSameOwnerAndExplicitIdsStillSelectOlderCaptures() {
        val frames = ScreenshotFrames()
        val frame = ScreenshotGeometry("old", 0, 0, 1080, 2400, 720, 1600)
        frames.save("one", frame)
        frames.save("one", frame.copy(id = "latest", imageWidth = 360, imageHeight = 800))
        frames.save("two", frame.copy(id = "other", imageWidth = 540, imageHeight = 1200))
        assertEquals(300f to 600f, frames.point("one", null, 0, 0, 1080, 2400, 100f, 200f))
        assertEquals(200f to 400f, frames.point("two", null, 0, 0, 1080, 2400, 100f, 200f))
        assertEquals(150f to 300f, frames.point("one", "old", 0, 0, 1080, 2400, 100f, 200f))
        assertEquals("stale_screenshot", assertThrows(DeviceFailure::class.java) {
            frames.point("one", "missing", 0, 0, 1080, 2400, 100f, 200f)
        }.code)
    }

    @Test
    fun missingIdRequiresCaptureAfterReleaseOrGeometryChange() {
        val frames = ScreenshotFrames()
        val frame = ScreenshotGeometry("frame", 0, 0, 1080, 2400, 720, 1600)
        frames.save("one", frame)
        assertEquals("screenshot_required", assertThrows(DeviceFailure::class.java) {
            frames.point("two", null, 0, 0, 1080, 2400, 0f, 0f)
        }.code)
        assertEquals("stale_screenshot", assertThrows(DeviceFailure::class.java) {
            frames.point("one", null, 0, 1, 2400, 1080, 0f, 0f)
        }.code)
        assertEquals("screenshot_required", assertThrows(DeviceFailure::class.java) {
            frames.point("one", null, 0, 0, 1080, 2400, 0f, 0f)
        }.code)
        frames.save("one", frame)
        frames.forget("one")
        assertEquals("screenshot_required", assertThrows(DeviceFailure::class.java) {
            frames.point("one", null, 0, 0, 1080, 2400, 0f, 0f)
        }.code)
    }

    @Test
    fun frameIdsAreOwnerScopedAndInvalidAfterGeometryChangesOrRelease() {
        val frames = ScreenshotFrames()
        val frame = ScreenshotGeometry("a", 0, 0, 1080, 2400, 720, 1600)
        frames.save("one", frame)
        frames.save("one", frame.copy(id = "new"))
        assertEquals(150f to 300f, frames.point("one", "a", 0, 0, 1080, 2400, 100f, 200f))
        assertThrows(DeviceFailure::class.java) { frames.point("two", "a", 0, 0, 1080, 2400, 100f, 200f) }
        assertThrows(DeviceFailure::class.java) { frames.point("one", "a", 0, 1, 2400, 1080, 100f, 200f) }
        assertThrows(DeviceFailure::class.java) { frames.point("one", "new", 0, 0, 1080, 2400, 100f, 200f) }
        frames.save("one", frame)
        frames.forget("one")
        assertThrows(DeviceFailure::class.java) { frames.point("one", "a", 0, 0, 1080, 2400, 100f, 200f) }
    }
}
