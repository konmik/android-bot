package com.zoffl.mybot.gateway.settings

import android.app.KeyguardManager
import android.content.Context
import android.hardware.display.DisplayManager
import android.view.Display
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

class ScreenStatus(private val context: Context, private val ioDispatcher: CoroutineDispatcher) {
    suspend fun unlocked(): Result<Boolean, String> = withContext(ioDispatcher) {
        captureResult("Could not check the screen state.") {
            val keyguard = context.getSystemService(KeyguardManager::class.java)
            context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)?.state == Display.STATE_ON &&
                !keyguard.isDeviceLocked && !keyguard.isKeyguardLocked
        }
    }
}
