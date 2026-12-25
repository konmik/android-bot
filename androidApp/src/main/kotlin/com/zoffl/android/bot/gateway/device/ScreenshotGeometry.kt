package com.zoffl.android.bot.gateway.device

import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.getOrElse

data class ScreenshotGeometry(
    val id: String,
    val displayId: Int,
    val rotation: Int,
    val screenWidth: Int,
    val screenHeight: Int,
    val imageWidth: Int,
    val imageHeight: Int,
)

fun ScreenshotGeometry.point(x: Float, y: Float): Result<Pair<Float, Float>, DeviceError> {
    if (!isCoordinateInBounds(x, imageWidth) || !isCoordinateInBounds(y, imageHeight)) {
        return Result.Failure(DeviceError("invalid_arguments", "Coordinates are outside the screenshot"))
    }
    return Result.Success(x * screenWidth / imageWidth to y * screenHeight / imageHeight)
}

private fun isCoordinateInBounds(value: Float, limit: Int): Boolean =
    value.isFinite() && value >= 0 && value < limit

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
    fun point(
        owner: String,
        id: String?,
        displayId: Int,
        rotation: Int,
        width: Int,
        height: Int,
        x: Float,
        y: Float,
    ): Result<Pair<Float, Float>, DeviceError> {
        val selected = findFrame(owners[owner], id).getOrElse { return Result.Failure(it) }
        if (!matchesDisplay(selected, displayId, rotation, width, height)) {
            owners.remove(owner)
            return Result.Failure(DeviceError("stale_screenshot", "Display geometry changed; capture a new screenshot"))
        }
        return selected.point(x, y)
    }

    private fun findFrame(
        frames: LinkedHashMap<String, ScreenshotGeometry>?,
        id: String?,
    ): Result<ScreenshotGeometry, DeviceError> =
        if (id == null) latestFrame(frames) else frameById(frames, id)

    private fun latestFrame(frames: LinkedHashMap<String, ScreenshotGeometry>?): Result<ScreenshotGeometry, DeviceError> {
        val frame = frames?.values?.lastOrNull()
            ?: return Result.Failure(DeviceError("screenshot_required", "Capture a screenshot before using coordinates"))
        return Result.Success(frame)
    }

    private fun frameById(
        frames: LinkedHashMap<String, ScreenshotGeometry>?,
        id: String,
    ): Result<ScreenshotGeometry, DeviceError> {
        val frame = frames?.get(id)
            ?: return Result.Failure(DeviceError("stale_screenshot", "The screenshot is unavailable; capture again"))
        return Result.Success(frame)
    }

    private fun matchesDisplay(
        frame: ScreenshotGeometry,
        displayId: Int,
        rotation: Int,
        width: Int,
        height: Int,
    ): Boolean = frame.displayId == displayId && frame.rotation == rotation && matchesSize(frame, width, height)

    private fun matchesSize(frame: ScreenshotGeometry, width: Int, height: Int): Boolean =
        frame.screenWidth == width && frame.screenHeight == height
}
