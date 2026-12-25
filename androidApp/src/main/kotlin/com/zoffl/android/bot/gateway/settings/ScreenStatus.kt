package com.zoffl.android.bot.gateway.settings

import com.zoffl.android.bot.util.AppDispatchers
import android.app.KeyguardManager
import android.content.Context
import android.hardware.display.DisplayManager
import android.view.Display
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import kotlinx.coroutines.withContext

class ScreenStatus(private val context: Context, private val dispatchers: AppDispatchers) {
    suspend fun unlocked(): Result<Boolean, String> = withContext(dispatchers.io) {
        captureResult("Could not check the screen state.") { isScreenUnlocked() }
    }

    private fun isScreenUnlocked(): Boolean {
        if (!isDefaultDisplayOn()) return false
        return isKeyguardUnlocked()
    }

    private fun isDefaultDisplayOn(): Boolean {
        val display = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
            ?: return false
        return isDisplayOn(display)
    }

    private fun isDisplayOn(display: Display): Boolean = display.state == Display.STATE_ON

    private fun isKeyguardUnlocked(): Boolean {
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        if (keyguard.isDeviceLocked) return false
        return isKeyguardDismissed(keyguard)
    }

    private fun isKeyguardDismissed(keyguard: KeyguardManager): Boolean = !keyguard.isKeyguardLocked
}
