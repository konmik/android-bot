package com.zoffl.mybot

import android.app.Application
import com.zoffl.mybot.di.deviceRuntimeModule
import com.zoffl.mybot.di.deviceModule
import com.zoffl.mybot.di.viewModelModule
import com.zoffl.mybot.di.sharedModule
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.startKoin

class MyBotApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        startKoin {
            androidContext(this@MyBotApplication)
            modules(sharedModule(), deviceModule(), deviceRuntimeModule(), viewModelModule())
        }
    }
}
