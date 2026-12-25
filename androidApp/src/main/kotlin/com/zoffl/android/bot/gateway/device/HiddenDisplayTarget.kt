package com.zoffl.android.bot.gateway.device

import android.graphics.Bitmap
import android.hardware.HardwareBuffer
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.handleFailure
import java.io.Closeable
import java.nio.ByteBuffer
import kotlin.math.sqrt

data class HiddenDisplayGeometry(val displayId: Int, val rotation: Int, val screenWidth: Int, val screenHeight: Int)
data class HiddenDisplayLaunch(val geometry: HiddenDisplayGeometry, val taskId: Int, val hidden: Boolean, val generation: Long)
data class HiddenDisplayDescription(val geometry: HiddenDisplayGeometry, val taskId: Int?)
data class HiddenCaptureResult(val geometry: HiddenDisplayGeometry, val width: Int, val height: Int, val pngBase64: String)
data class HiddenTakeoverEvent(val owner: String, val generation: Long)
data class HiddenOwnerDisplay(val displayId: Int, val isVirtual: Boolean, val geometry: HiddenDisplayGeometry)

const val VIRTUAL_SCREEN_PREVIEW_AREA_FRACTION = 1.0 / 8.0
val VIRTUAL_SCREEN_PREVIEW_LINEAR_SCALE: Double = sqrt(VIRTUAL_SCREEN_PREVIEW_AREA_FRACTION)

sealed interface HiddenPreviewEvent {
    data object Inactive : HiddenPreviewEvent
    data class Active(val width: Int, val height: Int) : HiddenPreviewEvent
}

enum class PreviewRenderOutcome {
    Rendered,
    Skipped,
    Disconnected,
}

interface PreviewFrameSink : Closeable {
    fun sendFrame(buffer: HardwareBuffer): PreviewRenderOutcome
}

class HiddenDisplayTarget(private val display: VirtualDisplay, private val reader: ImageReader) : Closeable {
    private val displayIdValue: Int = display.display.displayId
    private val frameLock = Any()
    private val captureLock = Any()
    private val renderLock = Any()
    private var selectedTaskId = -1
    private val trackedTaskIds = mutableSetOf<Int>()
    private var released = false
    private var takenOver = false
    private var hasFrame = false
    private var frameAt = 0L
    private var captureAfter = 0L
    private var frame: Image? = null
    private var capturing: Image? = null
    private var rendering: Image? = null

    fun displayId(): Int = displayIdValue
    fun taskId(): Int = synchronized(frameLock) { selectedTaskId }
    fun taskIds(): Set<Int> = synchronized(frameLock) { trackedTaskIds.toSet() }
    fun isTakenOver(): Boolean = synchronized(frameLock) { takenOver }
    fun hasFreshFrame(): Boolean = synchronized(frameLock) { hasFrame && frameAt >= captureAfter }
    fun takeOver() = synchronized(frameLock) { takenOver = true }

    fun recordTask(id: Int, selected: Boolean = false) = synchronized(frameLock) {
        if (selected) selectedTaskId = id
        trackedTaskIds.add(id)
        Unit
    }

    fun expectFreshFrame() = synchronized(frameLock) {
        captureAfter = System.nanoTime()
    }

    fun copyFrame(): Result<Bitmap, DeviceError> = synchronized(captureLock) {
        val image = acquireFrameForCapture()
            ?: return@synchronized Result.Failure(DeviceError("screenshot_failed", "screenshot_failed"))
        try {
            Result.Success(toBitmap(image))
        } finally {
            releaseCapturedFrame(image)
        }
    }

    private fun acquireFrameForCapture(): Image? = synchronized(frameLock) {
        val current = frame
        if (current != null) capturing = current
        current
    }

    private fun releaseCapturedFrame(image: Image) = synchronized(frameLock) {
        capturing = null
        closeIfUnusedLocked(image, rendering)
    }

    fun renderToSink(sink: PreviewFrameSink): Pair<Pair<Int, Int>?, PreviewRenderOutcome> = synchronized(renderLock) {
        val image = acquireFrameForRender() ?: return@synchronized null to PreviewRenderOutcome.Skipped
        try {
            sendImageToSink(image, sink)
        } finally {
            releaseRenderedFrame(image)
        }
    }

    private fun acquireFrameForRender(): Image? = synchronized(frameLock) {
        val current = frame
        if (current != null) rendering = current
        current
    }

    private fun sendImageToSink(image: Image, sink: PreviewFrameSink): Pair<Pair<Int, Int>?, PreviewRenderOutcome> {
        val buffer = image.hardwareBuffer ?: return null to PreviewRenderOutcome.Skipped
        val outcome = try {
            sink.sendFrame(buffer)
        } finally {
            buffer.close()
        }
        return if (outcome == PreviewRenderOutcome.Rendered) (image.width to image.height) to outcome else null to outcome
    }

    private fun releaseRenderedFrame(image: Image) = synchronized(frameLock) {
        rendering = null
        closeIfUnusedLocked(image, capturing)
    }

    private fun closeIfUnusedLocked(image: Image, other: Image?) {
        if (frame !== image) closeIfDifferent(image, other)
    }

    private fun closeIfDifferent(image: Image, other: Image?) {
        if (other !== image) image.close()
    }

    fun observeFrames(handler: Handler, onFrame: () -> Unit) {
        reader.setOnImageAvailableListener({ source ->
            if (acceptLatestFrame(source)) onFrame()
        }, handler)
    }

    private fun acceptLatestFrame(source: ImageReader): Boolean = synchronized(frameLock) {
        if (released) return false
        acquireAndStoreFrameLocked(source)
    }

    private fun acquireAndStoreFrameLocked(source: ImageReader): Boolean {
        val image = source.acquireLatestImage() ?: return false
        return storeFrameIfFreshLocked(image)
    }

    private fun storeFrameIfFreshLocked(image: Image): Boolean {
        if (image.timestamp < captureAfter) {
            image.close()
            return false
        }
        replaceFrame(image)
        hasFrame = true
        frameAt = image.timestamp
        return true
    }

    private fun replaceFrame(image: Image?) {
        val old = frame
        frame = image
        if (old != null && old !== capturing && old !== rendering) old.close()
    }

    private fun toBitmap(image: Image): Bitmap =
        copyHardwareBitmap(image.hardwareBuffer) ?: copySoftwareBitmap(image)

    private fun copyHardwareBitmap(buffer: HardwareBuffer?): Bitmap? {
        if (buffer == null) return null
        return try {
            copyWrappedHardwareBitmap(Bitmap.wrapHardwareBuffer(buffer, null))
        } finally {
            buffer.close()
        }
    }

    private fun copyWrappedHardwareBitmap(hwBitmap: Bitmap?): Bitmap? {
        if (hwBitmap == null) return null
        return try {
            hwBitmap.copy(Bitmap.Config.ARGB_8888, false)
        } finally {
            hwBitmap.recycle()
        }
    }

    private fun copySoftwareBitmap(image: Image): Bitmap {
        val plane = image.planes[0]
        val buffer = plane.buffer.duplicate()
        buffer.rewind()
        val width = image.width
        val height = image.height
        val rowPixels = plane.rowStride / plane.pixelStride
        if (needsTightCopy(rowPixels, width, height, buffer)) {
            return copyTightBitmap(buffer, plane.rowStride, width, height)
        }
        return copyPaddedBitmap(buffer, rowPixels, width, height)
    }

    private fun needsTightCopy(rowPixels: Int, width: Int, height: Int, buffer: ByteBuffer): Boolean {
        if (rowPixels <= width) return false
        return isBufferShort(buffer, rowPixels * height * 4)
    }

    private fun isBufferShort(buffer: ByteBuffer, requiredBytes: Int): Boolean =
        buffer.remaining() < requiredBytes

    private fun copyTightBitmap(buffer: ByteBuffer, rowStride: Int, width: Int, height: Int): Bitmap {
        val tight = ByteArray(width * height * 4)
        val rowBytes = width * 4
        for (y in 0 until height) {
            buffer.position(y * rowStride)
            buffer.get(tight, y * rowBytes, rowBytes)
        }
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(tight))
        return bitmap
    }

    private fun copyPaddedBitmap(buffer: ByteBuffer, rowPixels: Int, width: Int, height: Int): Bitmap {
        val padded = createPaddedBitmap(buffer, rowPixels, height)
        if (rowPixels == width) return padded
        return cropAndRecyclePadded(padded, width, height)
    }

    private fun createPaddedBitmap(buffer: ByteBuffer, rowPixels: Int, height: Int): Bitmap {
        val padded = Bitmap.createBitmap(rowPixels, height, Bitmap.Config.ARGB_8888)
        var copied = false
        return try {
            padded.copyPixelsFromBuffer(buffer)
            copied = true
            padded
        } finally {
            if (!copied) padded.recycle()
        }
    }

    private fun cropAndRecyclePadded(padded: Bitmap, width: Int, height: Int): Bitmap = try {
        Bitmap.createBitmap(padded, 0, 0, width, height)
    } finally {
        padded.recycle()
    }

    override fun close() = synchronized(captureLock) {
        synchronized(renderLock) {
            val alreadyReleased = synchronized(frameLock) {
                if (released) true else { replaceFrame(null); released = true; hasFrame = false; false }
            }
            if (alreadyReleased) return@synchronized
            captureResult({}) { reader.setOnImageAvailableListener(null, null) }.handleFailure { }
            captureResult({}) { display.release() }.handleFailure { }
            captureResult({}) { reader.close() }.handleFailure { }
        }
    }
}
