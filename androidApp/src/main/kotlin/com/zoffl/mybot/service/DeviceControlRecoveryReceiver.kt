package com.zoffl.mybot.service

import android.app.ForegroundServiceStartNotAllowedException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.zoffl.mybot.stateful.device.AndroidAdbSetup
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class DeviceControlRecoveryReceiver(
    private val setup: AndroidAdbSetup,
    private val ioDispatcher: CoroutineDispatcher,
) : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val pending = goAsync()
        val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
        scope.launch {
            try {
                if (setup.start()) {
                    try {
                        context.startForegroundService(
                            Intent().setClassName(context, "com.zoffl.mybot.service.SessionService")
                                .setAction("com.zoffl.mybot.RECOVER_DEVICE_CONTROL")
                        )
                    } catch (error: ForegroundServiceStartNotAllowedException) {
                        Log.w("DeviceControlRecovery", "Could not start session service.", error)
                    }
                }
            } finally {
                pending?.finish()
                scope.cancel()
            }
        }
    }
}
