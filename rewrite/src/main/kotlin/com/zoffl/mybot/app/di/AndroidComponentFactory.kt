package com.zoffl.mybot.app.di

import android.app.AppComponentFactory
import android.app.Activity
import android.app.Service
import android.content.Intent
import com.zoffl.mybot.app.gateway.pi.PiProcessService
import com.zoffl.mybot.app.MainActivity
import org.koin.mp.KoinPlatform

@Suppress("unused")
class AndroidComponentFactory : AppComponentFactory() {
    override fun instantiateActivity(cl: ClassLoader, className: String, intent: Intent?): Activity =
        when (className) {
            MainActivity::class.java.name -> MainActivity(KoinPlatform.getKoin().get())
            else -> super.instantiateActivity(cl, className, intent)
        }

    override fun instantiateService(cl: ClassLoader, className: String, intent: Intent?): Service =
        when (className) {
            PiProcessService::class.java.name -> KoinPlatform.getKoin().get<PiProcessService>()
            else -> super.instantiateService(cl, className, intent)
        }
}
