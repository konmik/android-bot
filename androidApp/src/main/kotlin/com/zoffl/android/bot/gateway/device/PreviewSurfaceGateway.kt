package com.zoffl.android.bot.gateway.device

import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.Rect
import android.hardware.HardwareBuffer
import android.view.Surface
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow

class PreviewSurfaceGateway {
    private val lock = Any()
    private val renderPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var current: Surface? = null
    private var generation = 0L
    private val mutableChanges = MutableSharedFlow<Long>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val changes: Flow<Long> = mutableChanges.asSharedFlow()

    fun attach(surface: Surface): Long {
        val next = synchronized(lock) {
            current = surface
            generation += 1L
            generation
        }
        mutableChanges.tryEmit(next)
        return next
    }

    fun detach(surface: Surface): Long {
        val changed = synchronized(lock) {
            if (current === surface) {
                current = null
                generation += 1L
                generation to true
            } else {
                generation to false
            }
        }
        if (changed.second) mutableChanges.tryEmit(changed.first)
        return changed.first
    }

    fun currentSurface(): Surface? = synchronized(lock) {
        current?.takeIf { it.isValid }
    }

    fun currentGeneration(): Long = synchronized(lock) {
        generation
    }

    fun renderHardwareBuffer(buffer: HardwareBuffer): Boolean = synchronized(lock) {
        val surface = validSurfaceLocked() ?: return false
        drawHardwareBufferToSurface(surface, buffer)
    }

    private fun validSurfaceLocked(): Surface? {
        val surface = current ?: return null
        return takeValidSurface(surface)
    }

    private fun takeValidSurface(surface: Surface): Surface? =
        if (surface.isValid) surface else null

    private fun drawHardwareBufferToSurface(surface: Surface, buffer: HardwareBuffer): Boolean {
        val hwBitmap = wrapHardwareBufferOrNull(buffer) ?: return false
        return drawAndRecycleBitmap(surface, hwBitmap)
    }

    private fun wrapHardwareBufferOrNull(buffer: HardwareBuffer): Bitmap? = try {
        Bitmap.wrapHardwareBuffer(buffer, null)
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: IllegalStateException) {
        null
    }

    private fun drawAndRecycleBitmap(surface: Surface, hwBitmap: Bitmap): Boolean = try {
        drawBitmapOnSurface(surface, hwBitmap)
        true
    } catch (_: IllegalArgumentException) {
        false
    } catch (_: IllegalStateException) {
        false
    } catch (_: Surface.OutOfResourcesException) {
        false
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
