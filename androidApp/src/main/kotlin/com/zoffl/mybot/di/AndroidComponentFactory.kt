package com.zoffl.mybot.di

import android.app.Activity
import android.app.AppComponentFactory
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ContentProvider
import android.content.Intent
import com.zoffl.mybot.MainActivity
import com.zoffl.mybot.service.DeviceControlRecoveryReceiver
import com.zoffl.mybot.service.SessionService
import com.zoffl.mybot.service.adb.AdbPairingService
import com.zoffl.mybot.service.device.AdbInputMethod
import com.zoffl.mybot.service.device.AdbInputProvider
import com.zoffl.mybot.service.schedule.ScheduleReceiver
import com.zoffl.mybot.service.schedule.ScheduleService
import org.koin.mp.KoinPlatform

class AndroidComponentFactory : AppComponentFactory() {
    override fun instantiateActivity(cl: ClassLoader, className: String, intent: Intent?): Activity = when (className) {
        MainActivity::class.java.name -> KoinPlatform.getKoin().get<MainActivity>()
        else -> super.instantiateActivity(cl, className, intent)
    }

    override fun instantiateService(cl: ClassLoader, className: String, intent: Intent?): Service = when (className) {
        SessionService::class.java.name -> KoinPlatform.getKoin().get<SessionService>()
        AdbInputMethod::class.java.name -> KoinPlatform.getKoin().get<AdbInputMethod>()
        AdbPairingService::class.java.name -> KoinPlatform.getKoin().get<AdbPairingService>()
        ScheduleService::class.java.name -> KoinPlatform.getKoin().get<ScheduleService>()
        else -> super.instantiateService(cl, className, intent)
    }

    override fun instantiateProvider(cl: ClassLoader, className: String): ContentProvider = when (className) {
        AdbInputProvider::class.java.name -> AdbInputProvider(
            lazy { KoinPlatform.getKoin().get() },
            lazy { KoinPlatform.getKoin().get() },
            lazy { KoinPlatform.getKoin().get() },
            lazy { KoinPlatform.getKoin().get() },
            lazy { KoinPlatform.getKoin().get() },
        )
        else -> super.instantiateProvider(cl, className)
    }

    override fun instantiateReceiver(cl: ClassLoader, className: String, intent: Intent?): BroadcastReceiver = when (className) {
        DeviceControlRecoveryReceiver::class.java.name -> KoinPlatform.getKoin().get<DeviceControlRecoveryReceiver>()
        ScheduleReceiver::class.java.name -> KoinPlatform.getKoin().get<ScheduleReceiver>()
        else -> super.instantiateReceiver(cl, className, intent)
    }
}
