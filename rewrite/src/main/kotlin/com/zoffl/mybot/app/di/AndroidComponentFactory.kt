package com.zoffl.mybot.app.di

import android.app.AppComponentFactory
import android.app.Service
import android.content.Intent
import com.zoffl.mybot.app.gateway.pi.PiProcessService
import org.koin.mp.KoinPlatform

@Suppress("unused")
class AndroidComponentFactory : AppComponentFactory() {
    override fun instantiateService(cl: ClassLoader, className: String, intent: Intent?): Service =
        when (className) {
            PiProcessService::class.java.name -> KoinPlatform.getKoin().get<PiProcessService>()
            else -> super.instantiateService(cl, className, intent)
        }
}
