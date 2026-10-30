package com.zoffl.mybot.di

import com.zoffl.mybot.device.DeviceRuntime
import org.koin.dsl.module
import org.koin.core.module.dsl.singleOf

val deviceRuntimeModule = module(createdAtStart = true) {
    singleOf(::DeviceRuntime)
}
