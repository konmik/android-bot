package com.zoffl.mybot.di

import com.zoffl.mybot.MainActivity
import com.zoffl.mybot.service.SessionService
import com.zoffl.mybot.service.SystemEventReceiver
import com.zoffl.mybot.service.adb.AdbPairingService
import com.zoffl.mybot.service.device.AdbInputMethod
import com.zoffl.mybot.service.device.AdbInputProvider
import com.zoffl.mybot.service.device.PreviewFrameProvider
import com.zoffl.mybot.service.schedule.ScheduleService
import org.koin.core.module.dsl.factoryOf
import org.koin.dsl.module

fun componentModule() = module {
    factoryOf(::MainActivity)
    factoryOf(::SessionService)
    factoryOf(::AdbInputMethod)
    factoryOf(::AdbInputProvider)
    factoryOf(::PreviewFrameProvider)
    factoryOf(::AdbPairingService)
    factoryOf(::ScheduleService)
    factoryOf(::SystemEventReceiver)
}
