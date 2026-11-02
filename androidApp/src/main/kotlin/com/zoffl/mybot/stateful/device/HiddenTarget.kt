package com.zoffl.mybot.stateful.device

import android.graphics.Bitmap
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.os.Handler
import com.zoffl.mybot.result.Result
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import com.zoffl.mybot.gateway.device.DeviceError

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

class HiddenTarget(private val display: VirtualDisplay, private val reader: ImageReader) : AutoCloseable {
    private val mutableState = MutableStateFlow(HiddenTargetState(display.display.displayId))
    val state = mutableState.asStateFlow()
    private var frame: Bitmap? = null

    fun recordTask(id: Int, selected: Boolean = false) {
        mutableState.update { it.copy(taskId = if (selected) id else it.taskId, taskIds = it.taskIds + id) }
    }

    fun takeOver() { mutableState.update { it.copy(takenOver = true) } }

    fun clearFrame() = synchronized(this) {
        val captureAfter = System.nanoTime()
        frame?.recycle()
        frame = null
        mutableState.update { it.copy(captureAfter = captureAfter, hasFrame = false) }
    }

    fun copyFrame(): Result<Bitmap, DeviceError> = synchronized(this) {
        val current = state.value
        val bitmap = frame
        if (bitmap == null || current.frameAt < current.captureAfter) return@synchronized Result.Failure(DeviceError("screenshot_failed", "screenshot_failed"))
        Result.Success(bitmap.copy(Bitmap.Config.ARGB_8888, false)!!)
    }

    fun observeFrames(handler: Handler) {
        reader.setOnImageAvailableListener({ source ->
            synchronized(this) {
                if (state.value.released) return@setOnImageAvailableListener
                source.acquireLatestImage()?.use { image ->
                    if (image.timestamp < state.value.captureAfter) return@setOnImageAvailableListener
                    val plane = image.planes[0]
                    val buffer = plane.buffer
                    val widthPixels = image.width
                    val heightPixels = image.height
                    val pixels = IntArray(widthPixels * heightPixels)
                    for (y in 0 until heightPixels) for (x in 0 until widthPixels) {
                        val at = y * plane.rowStride + x * plane.pixelStride
                        pixels[y * widthPixels + x] = ((buffer.get(at + 3).toInt() and 255) shl 24) or
                            ((buffer.get(at).toInt() and 255) shl 16) or
                            ((buffer.get(at + 1).toInt() and 255) shl 8) or (buffer.get(at + 2).toInt() and 255)
                    }
                    val received = Bitmap.createBitmap(pixels, widthPixels, heightPixels, Bitmap.Config.ARGB_8888)
                    val old = frame
                    frame = received
                    mutableState.update { it.copy(hasFrame = true, frameAt = image.timestamp) }
                    old?.recycle()
                }
            }
        }, handler)
    }

    override fun close() {
        synchronized(this) {
            frame?.recycle()
            frame = null
            mutableState.update { it.copy(released = true, hasFrame = false) }
        }
        try {
            reader.setOnImageAvailableListener(null, null)
        } finally {
            try { display.release() } finally { reader.close() }
        }
    }
}
