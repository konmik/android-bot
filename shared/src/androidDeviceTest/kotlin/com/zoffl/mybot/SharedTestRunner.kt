package com.zoffl.mybot

import android.app.Application
import androidx.test.runner.AndroidJUnitRunner
import com.zoffl.mybot.di.deviceModule
import com.zoffl.mybot.di.sharedModule
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.startKoin

class SharedTestRunner : AndroidJUnitRunner() {
    override fun onStart() {
        startKoin {
            androidContext(targetContext.applicationContext as Application)
            modules(sharedModule(koin), deviceModule())
        }
        super.onStart()
    }
}
