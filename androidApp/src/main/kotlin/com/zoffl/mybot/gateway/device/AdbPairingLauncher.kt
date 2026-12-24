package com.zoffl.mybot.gateway.device

import android.app.Application
import android.content.Intent
import android.provider.Settings
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult

class AdbPairingLauncher(private val app: Application) {
    fun start() {
        app.startForegroundService(Intent().setClassName(app, "com.zoffl.mybot.service.adb.AdbPairingService").setAction("com.zoffl.mybot.adb.START"))
    }

    fun openDeveloperOptions(): Result<Unit, String> = captureResult("Could not open developer options.") {
        app.startActivity(
            Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
        )
    }
}
