package com.zoffl.android.bot

import android.app.Application
import android.content.Context
import com.zoffl.android.bot.di.componentModule
import com.zoffl.android.bot.di.deviceModule
import com.zoffl.android.bot.di.sharedModule
import com.zoffl.android.bot.di.viewModelModule
import com.zoffl.android.bot.handler.device.DeviceCommandHandler
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.startKoin

class BotApplication : Application() {
    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        val app = startKoin {
            androidContext(this@BotApplication)
            modules(sharedModule(), deviceModule(), viewModelModule(), componentModule())
        }
        app.koin.get<DeviceCommandHandler>()
    }
}
