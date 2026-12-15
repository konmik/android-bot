package com.zoffl.mybot.gateway.device

import android.app.Application
import android.content.Intent

class AdbPairingLauncher(private val app: Application) {
    fun start() {
        app.startForegroundService(Intent().setClassName(app, "com.zoffl.mybot.service.adb.AdbPairingService").setAction("com.zoffl.mybot.adb.START"))
    }
}
