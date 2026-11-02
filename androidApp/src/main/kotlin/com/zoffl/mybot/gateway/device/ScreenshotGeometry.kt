package com.zoffl.mybot.gateway.device

import kotlin.math.roundToInt
import com.zoffl.mybot.result.Result

data class ScreenshotGeometry(
    val id: String,
    val displayId: Int,
    val rotation: Int,
    val screenWidth: Int,
    val screenHeight: Int,
    val imageWidth: Int,
    val imageHeight: Int,
) {
    fun point(x: Float, y: Float): Result<Pair<Float, Float>, DeviceError> {
        if (!x.isFinite() || !y.isFinite() || x < 0 || y < 0 || x >= imageWidth || y >= imageHeight) {
            return Result.Failure(DeviceError("invalid_arguments", "Coordinates are outside the screenshot"))
        }
        return Result.Success(x * screenWidth / imageWidth to y * screenHeight / imageHeight)
    }

    companion object {
        fun imageSize(width: Int, height: Int): Pair<Int, Int> {
            val scale = minOf(1.0, 720.0 / minOf(width, height))
            return (width * scale).roundToInt().coerceAtLeast(1) to
                (height * scale).roundToInt().coerceAtLeast(1)
        }
    }
}

class ScreenshotFrames {
    private val owners = mutableMapOf<String, LinkedHashMap<String, ScreenshotGeometry>>()

    @Synchronized
    fun save(owner: String, frame: ScreenshotGeometry) {
        val frames = owners.getOrPut(owner) { linkedMapOf() }
        frames[frame.id] = frame
        while (frames.size > 8) frames.remove(frames.keys.first())
    }

    @Synchronized
    fun forget(owner: String) {
        owners.remove(owner)
    }

    @Synchronized
    fun point(owner: String, id: String?, displayId: Int, rotation: Int, width: Int, height: Int,
        x: Float, y: Float): Result<Pair<Float, Float>, DeviceError> {
        val frames = owners[owner]
        val frame = if (id == null) {
            frames?.values?.lastOrNull()
                ?: return Result.Failure(DeviceError("screenshot_required", "Capture a screenshot before using coordinates"))
        } else {
            frames?.get(id)
                ?: return Result.Failure(DeviceError("stale_screenshot", "The screenshot is unavailable; capture again"))
        }
        if (frame.displayId != displayId || frame.rotation != rotation || frame.screenWidth != width || frame.screenHeight != height) {
            owners.remove(owner)
            return Result.Failure(DeviceError("stale_screenshot", "Display geometry changed; capture a new screenshot"))
        }
        return frame.point(x, y)
    }
}
