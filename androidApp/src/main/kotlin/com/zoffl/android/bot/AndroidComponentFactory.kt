package com.zoffl.android.bot

import android.app.Activity
import android.app.AppComponentFactory
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ContentProvider
import android.content.Intent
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
        AdbInputProvider::class.java.name -> KoinPlatform.getKoin().get<AdbInputProvider>()
        PreviewFrameProvider::class.java.name -> KoinPlatform.getKoin().get<PreviewFrameProvider>()
        else -> super.instantiateProvider(cl, className)
    }

    override fun instantiateReceiver(cl: ClassLoader, className: String, intent: Intent?): BroadcastReceiver = when (className) {
        SystemEventReceiver::class.java.name -> KoinPlatform.getKoin().get<SystemEventReceiver>()
        else -> super.instantiateReceiver(cl, className, intent)
    }
}
