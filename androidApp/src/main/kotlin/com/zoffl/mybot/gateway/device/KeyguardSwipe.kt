package com.zoffl.mybot.gateway.device

import android.os.SystemClock
import android.util.Log
import android.util.DisplayMetrics
import android.view.InputDevice
import android.view.InputEvent
import android.view.MotionEvent
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.handleFailure
import com.zoffl.mybot.result.captureResult
import kotlinx.coroutines.CancellationException

fun injectKeyguardSwipe(
    metrics: DisplayMetrics,
    checkActive: () -> Result<Unit, DeviceError>,
    send: (InputEvent) -> Result<Unit, DeviceError>,
    pause: (Long) -> Unit,
): Result<Unit, DeviceError> {
    val start = SystemClock.uptimeMillis()
    var pressedY: Float? = null
    try {
        return captureResult({ error -> DeviceError("screen_unlock_failed", error.message ?: "Screen unlock was not confirmed.") }) {
            for (step in 0..12) {
                checkActive().handleFailure { return Result.Failure(it) }
                val action = when (step) {
                    0 -> MotionEvent.ACTION_DOWN
                    12 -> MotionEvent.ACTION_UP
                    else -> MotionEvent.ACTION_MOVE
                }
                val y = metrics.heightPixels * (0.85f - 0.65f * step / 12)
                val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action,
                    metrics.widthPixels / 2f, y, 0)
                event.source = InputDevice.SOURCE_TOUCHSCREEN
                try {
                    checkActive().handleFailure { return Result.Failure(it) }
                    pressedY = y
                    send(event).handleFailure { return Result.Failure(it) }
                    if (action == MotionEvent.ACTION_UP) pressedY = null
                } finally {
                    event.recycle()
                }
                pause(20)
            }
        }
    } finally {
        cancelKeyguardTouch(metrics, start, pressedY, send)
    }
}

private fun cancelKeyguardTouch(
    metrics: DisplayMetrics,
    start: Long,
    y: Float?,
    send: (InputEvent) -> Result<Unit, DeviceError>,
) {
    if (y == null) return
    val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), MotionEvent.ACTION_CANCEL,
        metrics.widthPixels / 2f, y, 0)
    event.source = InputDevice.SOURCE_TOUCHSCREEN
    try {
        send(event).handleFailure { Log.w("ScreenUnlock", "Could not cancel the screen unlock gesture: ${it.message}") }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Log.w("ScreenUnlock", "Could not cancel the screen unlock gesture", error)
    } finally {
        event.recycle()
    }
}
