package com.zoffl.mybot.stateful.device

import android.graphics.Bitmap
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import com.zoffl.mybot.util.Result
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import com.zoffl.mybot.gateway.device.DeviceError
import java.io.Closeable

data class HiddenTargetState(
    val displayId: Int,
    val taskId: Int = -1,
    val taskIds: Set<Int> = emptySet(),
    val released: Boolean = false,
    val takenOver: Boolean = false,
    val hasFrame: Boolean = false,
    val frameAt: Long = 0,
    val captureAfter: Long = 0,
)

class HiddenTarget(private val display: VirtualDisplay, private val reader: ImageReader) : Closeable {
    private val mutableState = MutableStateFlow(HiddenTargetState(display.display.displayId))
    val state = mutableState.asStateFlow()
    private val frameLock = Any()
    private val captureLock = Any()
    private var frame: Image? = null
    private var capturing: Image? = null

    fun recordTask(id: Int, selected: Boolean = false) {
        mutableState.update { it.copy(taskId = if (selected) id else it.taskId, taskIds = it.taskIds + id) }
    }

    fun takeOver() { mutableState.update { it.copy(takenOver = true) } }

    fun clearFrame() = synchronized(frameLock) {
        val captureAfter = System.nanoTime()
        replaceFrame(null)
        mutableState.update { it.copy(captureAfter = captureAfter, hasFrame = false) }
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
                if (state.value.released) return@setOnImageAvailableListener
                val image = source.acquireLatestImage() ?: return@setOnImageAvailableListener
                val timestamp = image.timestamp
                if (timestamp < state.value.captureAfter) {
                    image.close()
                    return@setOnImageAvailableListener
                }
                replaceFrame(image)
                mutableState.update { it.copy(hasFrame = true, frameAt = timestamp) }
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
            mutableState.update { it.copy(released = true, hasFrame = false) }
        }
        try {
            reader.setOnImageAvailableListener(null, null)
        } finally {
            try { display.release() } finally { reader.close() }
        }
    }
}
