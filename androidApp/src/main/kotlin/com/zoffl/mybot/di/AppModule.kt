package com.zoffl.mybot.di

import android.app.Application
import com.zoffl.mybot.MyBotApplication
import com.zoffl.mybot.device.DeviceRuntime
import org.koin.dsl.module
import org.koin.core.module.dsl.singleOf

val appModule = module {
    singleOf(::createAppUiVisibility)
}

val deviceRuntimeModule = module(createdAtStart = true) {
    singleOf(::DeviceRuntime)
}

private fun createAppUiVisibility(application: Application) = (application as MyBotApplication).uiVisibility
