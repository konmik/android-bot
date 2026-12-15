package com.zoffl.mybot.di

import com.zoffl.mybot.MainActivity
import com.zoffl.mybot.service.DeviceControlRecoveryReceiver
import com.zoffl.mybot.service.SessionService
import com.zoffl.mybot.service.adb.AdbPairingService
import com.zoffl.mybot.service.device.AdbInputMethod
import com.zoffl.mybot.service.schedule.ScheduleReceiver
import com.zoffl.mybot.service.schedule.ScheduleService
import org.koin.core.module.dsl.factoryOf
import org.koin.dsl.module

fun componentModule() = module {
    factoryOf(::MainActivity)
    factoryOf(::SessionService)
    factoryOf(::AdbInputMethod)
    factoryOf(::AdbPairingService)
    factoryOf(::ScheduleService)
    factoryOf(::DeviceControlRecoveryReceiver)
    factoryOf(::ScheduleReceiver)
}
