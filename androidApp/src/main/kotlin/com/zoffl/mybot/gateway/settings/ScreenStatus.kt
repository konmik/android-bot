package com.zoffl.mybot.gateway.settings

import android.app.KeyguardManager
import android.content.Context
import android.hardware.display.DisplayManager
import android.view.Display

class ScreenStatus(private val context: Context) {
    fun unlocked(): Boolean {
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        return context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)?.state == Display.STATE_ON &&
            !keyguard.isDeviceLocked && !keyguard.isKeyguardLocked
    }
}
