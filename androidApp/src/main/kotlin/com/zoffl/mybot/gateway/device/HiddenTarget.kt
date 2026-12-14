package com.zoffl.mybot.gateway.device

import android.graphics.Bitmap
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import com.zoffl.mybot.util.Result
import java.io.Closeable

class HiddenTarget(private val display: VirtualDisplay, private val reader: ImageReader) : Closeable {
    val displayId: Int = display.display.displayId
    private val frameLock = Any()
    private val captureLock = Any()
    private var selectedTaskId: Int = -1
    private val trackedTaskIds = mutableSetOf<Int>()
    private var released: Boolean = false
    private var takenOver: Boolean = false
    private var hasFrame: Boolean = false
    private var frameAt: Long = 0
    private var captureAfter: Long = 0
    private var frame: Image? = null
    private var capturing: Image? = null

    fun taskId(): Int = synchronized(frameLock) { selectedTaskId }

    fun taskIds(): Set<Int> = synchronized(frameLock) { trackedTaskIds.toSet() }

    fun isReleased(): Boolean = synchronized(frameLock) { released }

    fun isTakenOver(): Boolean = synchronized(frameLock) { takenOver }

    fun hasFreshFrame(): Boolean = synchronized(frameLock) { hasFrame && frameAt >= captureAfter }

    fun recordTask(id: Int, selected: Boolean = false) = synchronized(frameLock) {
        if (selected) selectedTaskId = id
        trackedTaskIds.add(id)
        Unit
    }

    fun takeOver() = synchronized(frameLock) { takenOver = true }

    fun clearFrame() = synchronized(frameLock) {
        captureAfter = System.nanoTime()
        replaceFrame(null)
        hasFrame = false
    }

    fun copyFrame(): Result<Bitmap, DeviceError> = synchronized(captureLock) {
        val image = synchronized(frameLock) {
            frame?.also { capturing = it }
        } ?: return@synchronized Result.Failure(DeviceError("screenshot_failed", "screenshot_failed"))
        try {
            Result.Success(toBitmap(image))
        } finally {
            synchronized(frameLock) {
                capturing = null
                if (frame !== image) image.close()
            }
        }
    }

    fun observeFrames(handler: Handler) {
        reader.setOnImageAvailableListener({ source ->
            synchronized(frameLock) {
                if (released) return@setOnImageAvailableListener
                val image = source.acquireLatestImage() ?: return@setOnImageAvailableListener
                val timestamp = image.timestamp
                if (timestamp < captureAfter) {
                    image.close()
                    return@setOnImageAvailableListener
                }
                replaceFrame(image)
                hasFrame = true
                frameAt = timestamp
            }
        }, handler)
    }

    private fun replaceFrame(image: Image?) {
        val old = frame
        frame = image
        if (old !== capturing) old?.close()
    }

    private fun toBitmap(image: Image): Bitmap {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val widthPixels = image.width
        val heightPixels = image.height
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val pixels = IntArray(widthPixels * heightPixels)
        for (y in 0 until heightPixels) for (x in 0 until widthPixels) {
            val at = y * rowStride + x * pixelStride
            pixels[y * widthPixels + x] = ((buffer.get(at + 3).toInt() and 255) shl 24) or
                ((buffer.get(at).toInt() and 255) shl 16) or
                ((buffer.get(at + 1).toInt() and 255) shl 8) or (buffer.get(at + 2).toInt() and 255)
        }
        return Bitmap.createBitmap(pixels, widthPixels, heightPixels, Bitmap.Config.ARGB_8888)
    }

    override fun close() = synchronized(captureLock) {
        synchronized(frameLock) {
            replaceFrame(null)
            released = true
            hasFrame = false
        }
        try {
            reader.setOnImageAvailableListener(null, null)
        } finally {
            try { display.release() } finally { reader.close() }
        }
    }
}
