package com.zoffl.android.bot.gateway.device

import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.Rect
import android.hardware.HardwareBuffer
import android.view.Surface
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.flatMap

class PreviewSurfaceGateway {
    private val lock = Any()
    private val renderPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var current: Surface? = null

    fun attach(surface: Surface) {
        synchronized(lock) {
            current = surface
        }
    }

    fun detach(surface: Surface): Boolean = synchronized(lock) {
        if (current === surface) {
            current = null
            true
        } else {
            false
        }
    }

    fun renderHardwareBuffer(buffer: HardwareBuffer): Result<Unit, String> = synchronized(lock) {
        val surface = current?.takeIf { it.isValid } ?: return Result.Failure("Preview surface is unavailable.")
        wrapHardwareBuffer(buffer).flatMap { hwBitmap -> drawAndRecycleBitmap(surface, hwBitmap) }
    }

    private fun wrapHardwareBuffer(buffer: HardwareBuffer): Result<Bitmap, String> =
        captureResult("Could not wrap preview frame.") {
            Bitmap.wrapHardwareBuffer(buffer, null)
        }.flatMap { bitmap ->
            if (bitmap != null) Result.Success(bitmap) else Result.Failure("Could not wrap preview frame.")
        }

    private fun drawAndRecycleBitmap(surface: Surface, hwBitmap: Bitmap): Result<Unit, String> = try {
        captureResult("Could not render preview frame.") {
            drawBitmapOnSurface(surface, hwBitmap)
        }
    } finally {
        hwBitmap.recycle()
    }

    private fun drawBitmapOnSurface(surface: Surface, hwBitmap: Bitmap) {
        val canvas = surface.lockHardwareCanvas()
        try {
            canvas.drawBitmap(hwBitmap, null, Rect(0, 0, canvas.width, canvas.height), renderPaint)
        } finally {
            surface.unlockCanvasAndPost(canvas)
        }
    }
}
