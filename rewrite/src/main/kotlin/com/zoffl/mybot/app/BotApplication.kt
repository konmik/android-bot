package com.zoffl.mybot.app

import android.app.Application
import com.zoffl.mybot.app.di.appModule
import com.zoffl.mybot.app.di.piServiceModule
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.startKoin

const val PI_PROCESS_SUFFIX = ":pi"

fun isPiProcess(processName: String?): Boolean = processName?.endsWith(PI_PROCESS_SUFFIX) == true

class BotApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        val module = if (isPiProcess(getProcessName())) piServiceModule() else appModule()
        startKoin {
            androidContext(this@BotApplication)
            modules(module)
        }
    }
}
