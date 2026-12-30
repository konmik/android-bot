package com.zoffl.android.bot.gateway.device

import android.annotation.SuppressLint
import android.os.SystemClock
import android.view.InputDevice
import android.view.InputEvent
import android.view.MotionEvent
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

@SuppressLint("PrivateApi")
class HiddenGestureCanceller(private val dispatchers: AppDispatchers) {
    suspend fun cancelGesture(displayId: Int, x: Float, y: Float): Result<Unit, DeviceError> = withContext(dispatchers.io) {
        val now = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, x, y, 0)
        try {
            currentCoroutineContext().ensureActive()
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            InputEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType).invoke(event, displayId)
            val type = Class.forName("android.hardware.input.InputManagerGlobal")
            type.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType)
                .invoke(type.getMethod("getInstance").invoke(null), event, 2)
            Result.Success(Unit)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            Result.Failure(DeviceError("adb_failed", error.message ?: "Failed to cancel hidden gesture."))
        } finally {
            event.recycle()
        }
    }
}
