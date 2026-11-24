package com.zoffl.mybot.app

import android.app.Application
import com.zoffl.mybot.app.di.appModule
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.startKoin

class BotApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        startKoin {
            androidContext(this@BotApplication)
            modules(appModule())
        }
    }
}
