package com.zoffl.mybot.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.zoffl.mybot.stateful.device.AndroidAdbSetup

class DeviceControlRecoveryReceiver(private val setup: AndroidAdbSetup) : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        setup.start(context)
        if (setup.state.value.enabled) context.startForegroundService(
            Intent(context, SessionService::class.java).setAction(SessionService.RECOVER_DEVICE_CONTROL)
        )
    }
}
