package com.zoffl.android.bot

import android.app.Application
import android.content.Context
import com.zoffl.mybot.di.componentModule
import com.zoffl.mybot.di.deviceModule
import com.zoffl.mybot.di.sharedModule
import com.zoffl.mybot.di.viewModelModule
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.startKoin

class MyBotApplication : Application() {
    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        startKoin {
            androidContext(this@MyBotApplication)
            modules(sharedModule(), deviceModule(), viewModelModule(), componentModule())
        }
    }
}
