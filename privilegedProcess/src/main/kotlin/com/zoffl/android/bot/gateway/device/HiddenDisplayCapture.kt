package com.zoffl.android.bot.gateway.device

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.hardware.HardwareBuffer
import android.hardware.display.DisplayManager
import android.util.Base64
import android.util.DisplayMetrics
import androidx.core.graphics.createBitmap
import androidx.core.graphics.scale
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.closeQuietly
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.runQuietly
import java.io.ByteArrayOutputStream
import java.lang.Process as SystemProcess
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

private const val MAX_SCREENSHOT_SHORT_SIDE = 720

fun hiddenScreenshotScale(width: Int, height: Int): Double =
    minOf(1.0, MAX_SCREENSHOT_SHORT_SIDE.toDouble() / minOf(width, height))

fun readHiddenDisplayGeometry(context: Context, displayId: Int): Result<HiddenDisplayGeometry, DeviceError> {
    val display = context.getSystemService(DisplayManager::class.java).getDisplay(displayId)
        ?: return Result.Failure(DeviceError("display_unavailable", "display_unavailable"))
    val metrics = DisplayMetrics()
    display.getRealMetrics(metrics)
    return Result.Success(HiddenDisplayGeometry(displayId, display.rotation, metrics.widthPixels, metrics.heightPixels))
}

fun matchesHiddenGeometry(expected: HiddenDisplayGeometry, actual: HiddenDisplayGeometry): Boolean =
    (expected.rotation == actual.rotation) and
        (expected.screenWidth == actual.screenWidth) and
        (expected.screenHeight == actual.screenHeight)

suspend fun capturePhysicalDisplayScreenshot(
    context: Context,
    displayId: Int,
): Result<HiddenCaptureResult, DeviceError> {
    currentCoroutineContext().ensureActive()
    val before = readHiddenDisplayGeometry(context, displayId).getOrElse { return Result.Failure(it) }
    val bitmap = captureScreencapBitmap().getOrElse { return Result.Failure(it) }
    return encodeAndRecycle(context, displayId, before, bitmap)
}

fun encodeHardwareBufferCapture(
    context: Context,
    displayId: Int,
    before: HiddenDisplayGeometry,
    buffer: HardwareBuffer,
): Result<HiddenCaptureResult, DeviceError>? {
    val bitmap = copyHardwareBitmap(buffer) ?: return null
    return encodeAndRecycle(context, displayId, before, bitmap)
}

fun encodeSoftwarePixelsCapture(
    context: Context,
    displayId: Int,
    before: HiddenDisplayGeometry,
    width: Int,
    height: Int,
    rowStride: Int,
    pixelStride: Int,
    buffer: ByteBuffer,
): Result<HiddenCaptureResult, DeviceError> =
    encodeAndRecycle(context, displayId, before, copySoftwareBitmap(width, height, rowStride, pixelStride, buffer))

private fun encodeAndRecycle(
    context: Context,
    displayId: Int,
    before: HiddenDisplayGeometry,
    bitmap: Bitmap,
): Result<HiddenCaptureResult, DeviceError> = try {
    encodeVerifiedBitmap(context, displayId, before, bitmap)
} finally {
    bitmap.recycle()
}

private fun encodeVerifiedBitmap(
    context: Context,
    displayId: Int,
    before: HiddenDisplayGeometry,
    bitmap: Bitmap,
): Result<HiddenCaptureResult, DeviceError> {
    if (!matchesBitmapDimensions(bitmap, before)) return staleScreenshotError()
    val encoded = encodeBitmapToResult(before, bitmap)
    return verifyCapturedDisplayGeometry(context, displayId, before, encoded)
}

private fun matchesBitmapDimensions(bitmap: Bitmap, geometry: HiddenDisplayGeometry): Boolean =
    (bitmap.width == geometry.screenWidth) and (bitmap.height == geometry.screenHeight)

private fun verifyCapturedDisplayGeometry(
    context: Context,
    displayId: Int,
    before: HiddenDisplayGeometry,
    encoded: HiddenCaptureResult,
): Result<HiddenCaptureResult, DeviceError> {
    val after = readHiddenDisplayGeometry(context, displayId).getOrElse { return Result.Failure(it) }
    return if (after == before) Result.Success(encoded) else staleScreenshotError()
}

private fun staleScreenshotError(): Result<HiddenCaptureResult, DeviceError> =
    Result.Failure(DeviceError("stale_screenshot", "stale_screenshot"))

private fun encodeBitmapToResult(geometry: HiddenDisplayGeometry, bitmap: Bitmap): HiddenCaptureResult {
    val scale = hiddenScreenshotScale(bitmap.width, bitmap.height)
    val targetWidth = (bitmap.width * scale).roundToInt()
    val targetHeight = (bitmap.height * scale).roundToInt()
    val scaled = scaleBitmapIfNeeded(bitmap, targetWidth, targetHeight)
    return try {
        val png = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.PNG, 100, png)
        val pngBase64 = Base64.encodeToString(png.toByteArray(), Base64.NO_WRAP)
        HiddenCaptureResult(geometry, scaled.width, scaled.height, pngBase64)
    } finally {
        if (scaled !== bitmap) scaled.recycle()
    }
}

private fun scaleBitmapIfNeeded(bitmap: Bitmap, targetWidth: Int, targetHeight: Int): Bitmap =
    if ((targetWidth == bitmap.width) and (targetHeight == bitmap.height)) bitmap
    else bitmap.scale(targetWidth, targetHeight)

private fun copyHardwareBitmap(buffer: HardwareBuffer): Bitmap? {
    val wrapped = Bitmap.wrapHardwareBuffer(buffer, null) ?: return null
    return try {
        wrapped.copy(Bitmap.Config.ARGB_8888, false)
    } finally {
        wrapped.recycle()
    }
}

private fun copySoftwareBitmap(
    width: Int,
    height: Int,
    rowStride: Int,
    pixelStride: Int,
    source: ByteBuffer,
): Bitmap {
    val buffer = source.duplicate().apply { rewind() }
    val rowPixels = rowStride / pixelStride
    return if (rowPixels > width && buffer.remaining() < rowPixels * height * 4) {
        copyTightBitmap(buffer, rowStride, width, height)
    } else {
        copyPaddedBitmap(buffer, rowPixels, width, height)
    }
}

private fun copyTightBitmap(buffer: ByteBuffer, rowStride: Int, width: Int, height: Int): Bitmap {
    val tight = ByteArray(width * height * 4)
    val rowBytes = width * 4
    for (y in 0 until height) {
        buffer.position(y * rowStride)
        buffer.get(tight, y * rowBytes, rowBytes)
    }
    return createBitmap(width, height).apply { copyPixelsFromBuffer(ByteBuffer.wrap(tight)) }
}

private fun copyPaddedBitmap(buffer: ByteBuffer, rowPixels: Int, width: Int, height: Int): Bitmap {
    val padded = createBitmap(rowPixels, height)
    var copied = false
    try {
        padded.copyPixelsFromBuffer(buffer)
        copied = true
    } finally {
        if (!copied) padded.recycle()
    }
    if (rowPixels == width) return padded
    return try {
        Bitmap.createBitmap(padded, 0, 0, width, height)
    } finally {
        padded.recycle()
    }
}

private suspend fun captureScreencapBitmap(): Result<Bitmap, DeviceError> {
    val process = startScreencapProcess(currentCoroutineContext()) ?: return screenshotFailure()
    var decoded: Bitmap? = null
    var succeeded = false
    val cancellationHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
        if (cause is CancellationException) destroyLiveProcess(process)
    }
    return try {
        currentCoroutineContext().ensureActive()
        decoded = BitmapFactory.decodeStream(process.inputStream)
        currentCoroutineContext().ensureActive()
        val result = finishScreencap(process, decoded)
        succeeded = result is Result.Success
        result
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        screenshotFailure()
    } finally {
        cancellationHandle?.dispose()
        cleanupScreencap(process, decoded, succeeded)
    }
}

private fun startScreencapProcess(context: CoroutineContext): SystemProcess? = try {
    ProcessBuilder("screencap", "-p").start()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    context.ensureActive()
    null
}

private fun finishScreencap(process: SystemProcess, decoded: Bitmap?): Result<Bitmap, DeviceError> {
    if (!process.waitFor(5, TimeUnit.SECONDS)) return screenshotFailure()
    if (process.exitValue() != 0) return screenshotFailure()
    return if (decoded != null) Result.Success(decoded) else screenshotFailure()
}

private fun screenshotFailure(): Result<Bitmap, DeviceError> =
    Result.Failure(DeviceError("screenshot_failed", "screenshot_failed"))

private fun cleanupScreencap(process: SystemProcess, decoded: Bitmap?, succeeded: Boolean) {
    if (!succeeded) recycleIfFailed(decoded)
    destroyLiveProcess(process)
    process.inputStream.closeQuietly()
    process.outputStream.closeQuietly()
    process.errorStream.closeQuietly()
}

private fun recycleIfFailed(decoded: Bitmap?) {
    decoded?.recycle()
}

private fun destroyLiveProcess(process: SystemProcess) = runQuietly {
    if (process.isAlive) process.destroyForcibly()
}
