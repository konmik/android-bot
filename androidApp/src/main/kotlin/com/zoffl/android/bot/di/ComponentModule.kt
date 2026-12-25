package com.zoffl.android.bot.di

import com.zoffl.android.bot.AdbInputMethod
import com.zoffl.android.bot.AdbInputProvider
import com.zoffl.android.bot.AdbPairingService
import com.zoffl.android.bot.MainActivity
import com.zoffl.android.bot.PreviewFrameProvider
import com.zoffl.android.bot.ScheduleService
import com.zoffl.android.bot.SessionService
import com.zoffl.android.bot.SystemEventReceiver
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
