package com.zoffl.mybot.settings

import android.app.KeyguardManager
import android.content.Context
import android.hardware.display.DisplayManager
import android.view.Display
import com.zoffl.mybot.device.DeviceFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

class ScreenUnlockService internal constructor(
    private val credentials: ScreenCredentials,
    private val screenUnlocked: () -> Boolean,
    private val unlock: ScreenUnlock,
) {
    internal suspend fun requireUnlocked(owner: String) {
        credentials.useCredential { attempt ->
            if (screenUnlocked()) return@useCredential
            try {
                attempt.reserve()
                currentCoroutineContext().ensureActive()
                unlock(owner, attempt.kind, attempt.secret)
                currentCoroutineContext().ensureActive()
                if (!screenUnlocked()) throw failed()
                attempt.confirm()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                throw failed()
            }
            if (!screenUnlocked()) throw failed()
        }
    }

    private fun failed() = DeviceFailure("screen_unlock_failed", "Screen unlock was not confirmed. Replace the screen credential in Settings.")
}

internal fun screenUnlocked(context: Context): Boolean {
    val keyguard = context.getSystemService(KeyguardManager::class.java)
    return context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)?.state == Display.STATE_ON &&
        !keyguard.isDeviceLocked && !keyguard.isKeyguardLocked
}
