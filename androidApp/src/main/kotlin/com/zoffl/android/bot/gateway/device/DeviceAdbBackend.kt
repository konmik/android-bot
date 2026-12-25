package com.zoffl.android.bot.gateway.device

import com.zoffl.android.bot.util.AppDispatchers
import android.content.Context
import android.os.SystemClock
import android.util.Base64
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.map
import java.io.File
import java.util.UUID
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

data class InputLeaseGrant(val token: String, val expiresAt: Long)

data class ScreenshotResult(
    val screenshotId: String, val displayId: Int, val rotation: Int, val path: String,
    val width: Int, val height: Int, val screenWidth: Int, val screenHeight: Int,
    val scaleX: Double, val scaleY: Double,
)

class DeviceAdbBackend(
    private val context: Context,
    private val frames: ScreenshotFrames,
    private val hiddenApps: HiddenApps,
    private val dispatchers: AppDispatchers,
) {
    fun forget(owner: String) { frames.forget(owner) }

    suspend fun launchIntent(owner: String, policy: DisplayPolicy, display: ActionDisplay, spec: IntentLaunchSpec): Result<LaunchResult, DeviceError> {
        currentCoroutineContext().ensureActive()
        frames.forget(owner)
        return if (display == ActionDisplay.Hidden) hiddenApps.launch(owner, policy, spec)
        else hiddenApps.launchVisible(owner, policy, spec)
    }

    suspend fun screenshot(owner: String, policy: DisplayPolicy): Result<ScreenshotResult, DeviceError> = withContext(dispatchers.io) {
        val capture = hiddenApps.capture(owner, policy).getOrElse { return@withContext Result.Failure(it) }
        val geom = capture.geometry
        val frame = ScreenshotGeometry(UUID.randomUUID().toString(), geom.displayId, geom.rotation, geom.screenWidth, geom.screenHeight, capture.width, capture.height)
        val directory = File(context.filesDir, "device-control/screenshots")
        var allocatedFile: File? = null
        var saved = false
        try {
            val file = captureResult({ error -> DeviceError("screenshot_failed", error.message ?: "Could not save screenshot.") }) {
                directory.mkdirs()
                directory.listFiles()?.sortedByDescending { it.lastModified() }?.drop(7)?.forEach { it.delete() }
                File.createTempFile("capture-", ".png", directory).also { file ->
                    allocatedFile = file
                    file.writeBytes(Base64.decode(capture.pngBase64, Base64.DEFAULT))
                }
            }.getOrElse { return@withContext Result.Failure(it) }
            currentCoroutineContext().ensureActive()
            hiddenApps.checkAvailable(owner, policy).handleFailure { return@withContext Result.Failure(it) }
            frames.save(owner, frame)
            saved = true
            Result.Success(ScreenshotResult(
                frame.id, geom.displayId, frame.rotation, "/device-control/screenshots/${file.name}",
                frame.imageWidth, frame.imageHeight, frame.screenWidth, frame.screenHeight,
                frame.screenWidth.toDouble() / frame.imageWidth, frame.screenHeight.toDouble() / frame.imageHeight,
            ))
        } finally {
            if (!saved) allocatedFile?.let { captureResult({}) { it.delete() }.handleFailure { } }
        }
    }

    suspend fun tap(owner: String, policy: DisplayPolicy, x: Float, y: Float, screenshotId: String?, durationMs: Int?): Result<Unit, DeviceError> =
        gesture(owner, policy, "tap", x, y, x, y, screenshotId, durationMs ?: 80)

    suspend fun longPress(owner: String, policy: DisplayPolicy, x: Float, y: Float, screenshotId: String?, durationMs: Int?): Result<Unit, DeviceError> =
        gesture(owner, policy, "long-press", x, y, x, y, screenshotId, durationMs ?: 650)

    suspend fun swipe(
        owner: String, policy: DisplayPolicy, x1: Float, y1: Float, x2: Float, y2: Float, screenshotId: String?, durationMs: Int?,
    ): Result<Unit, DeviceError> = gesture(owner, policy, "swipe", x1, y1, x2, y2, screenshotId, durationMs ?: 400)

    suspend fun type(owner: String, policy: DisplayPolicy, lease: InputLeaseGrant, value: String): Result<Unit, DeviceError> =
        hiddenApps.typeText(owner, policy, lease.token, lease.expiresAt, value)

    suspend fun editorAction(owner: String, policy: DisplayPolicy, lease: InputLeaseGrant): Result<Unit, DeviceError> =
        hiddenApps.editorAction(owner, policy, lease.token, lease.expiresAt)

    suspend fun press(owner: String, policy: DisplayPolicy, action: String): Result<Unit, DeviceError> =
        hiddenApps.press(owner, policy, action)

    suspend fun waitForIdle(owner: String, policy: DisplayPolicy, quietMs: Int): Result<Unit, DeviceError> {
        var stableAt = SystemClock.uptimeMillis()
        var previous: IntArray? = null
        while (true) {
            currentCoroutineContext().ensureActive()
            val capture = hiddenApps.capture(owner, policy).getOrElse { return Result.Failure(it) }
            val current = sampleScreenshot(capture.pngBase64, dispatchers.io).getOrElse { return Result.Failure(it) }
            val baseline = previous
            if (baseline == null || screenshotSamplesDiffer(current, baseline)) {
                previous = current
                stableAt = SystemClock.uptimeMillis()
            }
            if (SystemClock.uptimeMillis() - stableAt >= quietMs) break
            delay(100.milliseconds)
        }
        return hiddenApps.displayGeometry(owner, policy).map {}
    }

    private suspend fun gesture(
        owner: String, policy: DisplayPolicy, operation: String,
        x1: Float, y1: Float, x2: Float, y2: Float, screenshotId: String?, durationMs: Int,
    ): Result<Unit, DeviceError> {
        val geom = hiddenApps.displayGeometry(owner, policy).getOrElse { return Result.Failure(it) }
        val first = frames.point(owner, screenshotId, geom.displayId, geom.rotation, geom.screenWidth, geom.screenHeight, x1, y1)
            .getOrElse { return Result.Failure(it) }
        val last = if (operation == "swipe") frames.point(owner, screenshotId, geom.displayId, geom.rotation, geom.screenWidth, geom.screenHeight, x2, y2)
            .getOrElse { return Result.Failure(it) } else first
        return hiddenApps.swipe(owner, policy, operation, first.first, first.second, last.first, last.second, durationMs, geom)
    }
}
