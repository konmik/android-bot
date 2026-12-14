package com.zoffl.mybot.gateway.device

import android.app.Application
import android.content.Intent
import com.zoffl.mybot.service.adb.AdbPairingService

class AdbPairingLauncher(private val app: Application) {
    fun start() {
        app.startForegroundService(Intent(app, AdbPairingService::class.java).setAction(AdbPairingService.START))
    }
}
