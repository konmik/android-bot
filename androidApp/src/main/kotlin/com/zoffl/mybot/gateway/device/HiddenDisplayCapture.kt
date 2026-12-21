package com.zoffl.mybot.gateway.device

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.hardware.display.DisplayManager
import android.os.SystemClock
import android.util.Base64
import android.util.DisplayMetrics
import androidx.core.graphics.scale
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.lang.Process as SystemProcess
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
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
    expected.rotation == actual.rotation &&
        expected.screenWidth == actual.screenWidth &&
        expected.screenHeight == actual.screenHeight

fun matchesHiddenBitmapSize(bitmap: Bitmap, geom: HiddenDisplayGeometry): Boolean =
    bitmap.width == geom.screenWidth && bitmap.height == geom.screenHeight

fun encodeHiddenCaptureBitmap(geom: HiddenDisplayGeometry, bitmap: Bitmap): HiddenCaptureResult {
    val scale = hiddenScreenshotScale(bitmap.width, bitmap.height)
    val targetWidth = (bitmap.width * scale).roundToInt()
    val targetHeight = (bitmap.height * scale).roundToInt()
    val scaled = scaleBitmapIfNeeded(bitmap, targetWidth, targetHeight)
    return try {
        val png = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.PNG, 100, png)
        val pngBase64 = Base64.encodeToString(png.toByteArray(), Base64.NO_WRAP)
        HiddenCaptureResult(geom, scaled.width, scaled.height, pngBase64)
    } finally {
        if (scaled !== bitmap) scaled.recycle()
    }
}

private fun scaleBitmapIfNeeded(bitmap: Bitmap, targetWidth: Int, targetHeight: Int): Bitmap =
    if (targetWidth == bitmap.width && targetHeight == bitmap.height) bitmap
    else bitmap.scale(targetWidth, targetHeight)

suspend fun capturePhysicalDisplay(): Result<Bitmap, DeviceError> {
    val process = startScreencapProcess()
        ?: return Result.Failure(DeviceError("screenshot_failed", "screenshot_failed"))
    var decoded: Bitmap? = null
    var succeeded = false
    return try {
        currentCoroutineContext().ensureActive()
        decoded = BitmapFactory.decodeStream(process.inputStream)
        val result = finishScreencap(process, decoded)
        succeeded = result is Result.Success
        result
    } finally {
        cleanupScreencap(process, decoded, succeeded)
    }
}

private fun startScreencapProcess(): SystemProcess? = try {
    ProcessBuilder("screencap", "-p").start()
} catch (_: Exception) {
    null
}

private fun finishScreencap(process: SystemProcess, decoded: Bitmap?): Result<Bitmap, DeviceError> {
    if (!process.waitFor(5, TimeUnit.SECONDS)) return screenshotFailed()
    return finishExitedScreencap(process, decoded)
}

private fun finishExitedScreencap(process: SystemProcess, decoded: Bitmap?): Result<Bitmap, DeviceError> {
    if (process.exitValue() != 0) return screenshotFailed()
    return finishDecodedScreencap(decoded)
}

private fun finishDecodedScreencap(decoded: Bitmap?): Result<Bitmap, DeviceError> =
    if (decoded != null) Result.Success(decoded) else screenshotFailed()

private fun screenshotFailed(): Result<Bitmap, DeviceError> =
    Result.Failure(DeviceError("screenshot_failed", "screenshot_failed"))

private fun cleanupScreencap(process: SystemProcess, decoded: Bitmap?, succeeded: Boolean) {
    recycleFailedBitmap(decoded, succeeded)
    destroyLiveProcess(process)
    closeQuietly(process.inputStream)
    closeQuietly(process.outputStream)
    closeQuietly(process.errorStream)
}

private fun recycleFailedBitmap(decoded: Bitmap?, succeeded: Boolean) {
    if (!succeeded) recycleIfPresent(decoded)
}

private fun recycleIfPresent(decoded: Bitmap?) {
    decoded?.recycle()
}

private fun destroyLiveProcess(process: SystemProcess) {
    if (process.isAlive) process.destroyForcibly()
}

private fun closeQuietly(closeable: Closeable) {
    captureResult({}) { closeable.close() }.handleFailure { }
}

fun hasMatchingHiddenTask(
    currentTasks: List<RunningTaskSummary>,
    acquired: HiddenDisplayTarget,
    resolved: ComponentName,
): Boolean = currentTasks.any { matchesActiveTask(it, acquired, resolved) }

fun hiddenIntentReplacesTask(intent: Intent): Boolean {
    val replaceMask = Intent.FLAG_ACTIVITY_MULTIPLE_TASK or
        Intent.FLAG_ACTIVITY_NEW_DOCUMENT or
        Intent.FLAG_ACTIVITY_CLEAR_TASK or
        Intent.FLAG_ACTIVITY_CLEAR_TOP
    return intent.flags and replaceMask != 0
}

private fun matchesActiveTask(task: RunningTaskSummary, acquired: HiddenDisplayTarget, resolved: ComponentName): Boolean =
    task.taskId == acquired.taskId() &&
        task.displayId == acquired.displayId() &&
        matchesComponent(task, resolved)

private fun matchesComponent(task: RunningTaskSummary, resolved: ComponentName): Boolean =
    task.topPackageName == resolved.packageName && task.topClassName == resolved.className

fun addHiddenLaunchFlags(intent: Intent, continuing: Boolean) {
    val extra = if (continuing) 0 else Intent.FLAG_ACTIVITY_MULTIPLE_TASK
    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or extra)
}

fun findAndRecordLaunchedHiddenTask(
    acquired: HiddenDisplayTarget,
    packageName: String,
    currentTasks: List<RunningTaskSummary>,
): RunningTaskSummary? {
    for (task in currentTasks) {
        if (task.displayId != acquired.displayId()) continue
        acquired.recordTask(task.taskId)
        if (task.topPackageName == packageName) return task
    }
    return null
}

fun hasHiddenTargetMoved(active: HiddenDisplayTarget, currentTasks: List<RunningTaskSummary>): Boolean =
    currentTasks.any { it.taskId in active.taskIds() && it.displayId != active.displayId() }

suspend fun resolveHiddenDisplayForInput(
    context: Context,
    active: HiddenDisplayTarget?,
    expectedGeometry: HiddenDisplayGeometry?,
    isTextInput: Boolean,
    guardActive: suspend (HiddenDisplayTarget) -> Result<Unit, DeviceError>,
): Result<HiddenOwnerDisplay, DeviceError> {
    val displayId = active?.displayId() ?: 0
    val geom = resolveGeometryForInput(context, displayId, active, isTextInput, guardActive).getOrElse { return Result.Failure(it) }
    return validateInputDisplay(displayId, active, geom, expectedGeometry)
}

private suspend fun resolveGeometryForInput(
    context: Context,
    displayId: Int,
    active: HiddenDisplayTarget?,
    isTextInput: Boolean,
    guardActive: suspend (HiddenDisplayTarget) -> Result<Unit, DeviceError>,
): Result<HiddenDisplayGeometry, DeviceError> = when (val geomResult = readHiddenDisplayGeometry(context, displayId)) {
    is Result.Success -> geomResult
    is Result.Failure -> guardUnavailableInputDisplay(geomResult.error, active, isTextInput, guardActive)
}

private suspend fun guardUnavailableInputDisplay(
    error: DeviceError,
    active: HiddenDisplayTarget?,
    isTextInput: Boolean,
    guardActive: suspend (HiddenDisplayTarget) -> Result<Unit, DeviceError>,
): Result<HiddenDisplayGeometry, DeviceError> {
    if (active == null) return Result.Failure(error)
    return guardUnavailableTargetInput(error, active, isTextInput, guardActive)
}

private suspend fun guardUnavailableTargetInput(
    error: DeviceError,
    active: HiddenDisplayTarget,
    isTextInput: Boolean,
    guardActive: suspend (HiddenDisplayTarget) -> Result<Unit, DeviceError>,
): Result<HiddenDisplayGeometry, DeviceError> {
    if (!isUnavailableTextInput(error, isTextInput)) return Result.Failure(error)
    return guardUnavailableFailure(error, active, guardActive)
}

private suspend fun guardUnavailableFailure(
    error: DeviceError,
    active: HiddenDisplayTarget,
    guardActive: suspend (HiddenDisplayTarget) -> Result<Unit, DeviceError>,
): Result<HiddenDisplayGeometry, DeviceError> = when (val guarded = guardActive(active)) {
    is Result.Success -> Result.Failure(error)
    is Result.Failure -> guarded
}

private fun isUnavailableTextInput(error: DeviceError, isTextInput: Boolean): Boolean {
    if (!isTextInput) return false
    return error.code == "display_unavailable"
}

private fun validateInputDisplay(
    displayId: Int,
    active: HiddenDisplayTarget?,
    geom: HiddenDisplayGeometry,
    expectedGeometry: HiddenDisplayGeometry?,
): Result<HiddenOwnerDisplay, DeviceError> {
    if (expectedGeometry != null && !matchesHiddenGeometry(expectedGeometry, geom)) {
        return Result.Failure(DeviceError("stale_screenshot", "stale_screenshot"))
    }
    return Result.Success(HiddenOwnerDisplay(displayId, active != null, geom))
}

suspend fun executeHiddenCapture(
    context: Context,
    active: HiddenDisplayTarget?,
    guardTarget: suspend (HiddenDisplayTarget) -> Result<Unit, DeviceError>,
): Result<HiddenCaptureResult, DeviceError> {
    val displayId = active?.displayId() ?: 0
    val geom = readHiddenDisplayGeometry(context, displayId).getOrElse { return Result.Failure(it) }
    val bitmap = captureRawBitmap(active, guardTarget).getOrElse { return Result.Failure(it) }
    return try {
        encodeAndVerifyCapture(context, active, displayId, geom, bitmap, guardTarget)
    } finally {
        bitmap.recycle()
    }
}

private suspend fun captureRawBitmap(
    active: HiddenDisplayTarget?,
    guardTarget: suspend (HiddenDisplayTarget) -> Result<Unit, DeviceError>,
): Result<Bitmap, DeviceError> =
    if (active == null) capturePhysicalDisplay() else captureVirtualDisplay(active, guardTarget)

private suspend fun encodeAndVerifyCapture(
    context: Context,
    active: HiddenDisplayTarget?,
    displayId: Int,
    geom: HiddenDisplayGeometry,
    bitmap: Bitmap,
    guardTarget: suspend (HiddenDisplayTarget) -> Result<Unit, DeviceError>,
): Result<HiddenCaptureResult, DeviceError> {
    if (!matchesHiddenBitmapSize(bitmap, geom)) {
        return Result.Failure(DeviceError("stale_screenshot", "stale_screenshot"))
    }
    val encoded = encodeHiddenCaptureBitmap(geom, bitmap)
    verifyCaptureGeometry(context, displayId, geom).handleFailure { return Result.Failure(it) }
    guardCapturedTarget(active, guardTarget).handleFailure { return Result.Failure(it) }
    return Result.Success(encoded)
}

private fun verifyCaptureGeometry(context: Context, displayId: Int, before: HiddenDisplayGeometry): Result<Unit, DeviceError> {
    val after = readHiddenDisplayGeometry(context, displayId).getOrElse { return Result.Failure(it) }
    return if (after == before) Result.Success(Unit)
    else Result.Failure(DeviceError("stale_screenshot", "stale_screenshot"))
}

private suspend fun guardCapturedTarget(
    active: HiddenDisplayTarget?,
    guardTarget: suspend (HiddenDisplayTarget) -> Result<Unit, DeviceError>,
): Result<Unit, DeviceError> {
    if (active == null) return Result.Success(Unit)
    return guardTarget(active)
}

private suspend fun captureVirtualDisplay(
    active: HiddenDisplayTarget,
    guardTarget: suspend (HiddenDisplayTarget) -> Result<Unit, DeviceError>,
): Result<Bitmap, DeviceError> =
    when (val awaited = awaitFreshFrame(active, SystemClock.uptimeMillis() + 3000, guardTarget)) {
        is Result.Success -> active.copyFrame()
        is Result.Failure -> awaited
    }

private suspend fun awaitFreshFrame(
    active: HiddenDisplayTarget,
    deadline: Long,
    guardTarget: suspend (HiddenDisplayTarget) -> Result<Unit, DeviceError>,
): Result<Unit, DeviceError> {
    var guardResult: Result<Unit, DeviceError> = Result.Success(Unit)
    while (shouldContinueFreshFrameWait(active, deadline, guardResult)) {
        guardResult = waitForFreshFrameStep(active, guardTarget)
    }
    return guardResult
}

private fun shouldContinueFreshFrameWait(
    active: HiddenDisplayTarget,
    deadline: Long,
    lastResult: Result<Unit, DeviceError>,
): Boolean {
    if (lastResult is Result.Failure) return false
    return needsFreshFrameWait(active, deadline)
}

private fun needsFreshFrameWait(active: HiddenDisplayTarget, deadline: Long): Boolean {
    if (active.hasFreshFrame()) return false
    return isBeforeDeadline(deadline)
}

private fun isBeforeDeadline(deadline: Long): Boolean =
    SystemClock.uptimeMillis() < deadline

private suspend fun waitForFreshFrameStep(
    active: HiddenDisplayTarget,
    guardTarget: suspend (HiddenDisplayTarget) -> Result<Unit, DeviceError>,
): Result<Unit, DeviceError> {
    currentCoroutineContext().ensureActive()
    val guarded = guardTarget(active)
    if (guarded is Result.Failure) return guarded
    delay(50.milliseconds)
    return Result.Success(Unit)
}
