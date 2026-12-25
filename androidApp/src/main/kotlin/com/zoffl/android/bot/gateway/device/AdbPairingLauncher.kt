package com.zoffl.android.bot.gateway.device

import android.app.Application
import android.content.Intent
import android.provider.Settings
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult

class AdbPairingLauncher(private val app: Application) {
    fun start() {
        app.startForegroundService(Intent().setClassName(app, "com.zoffl.android.bot.AdbPairingService").setAction("com.zoffl.android.bot.adb.START"))
    }

    fun openDeveloperOptions(): Result<Unit, String> = captureResult("Could not open developer options.") {
        app.startActivity(
            Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
        )
    }
}
