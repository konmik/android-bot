package com.zoffl.mybot.di

import com.zoffl.mybot.service.device.DeviceRuntime
import org.koin.dsl.module
import org.koin.core.module.dsl.singleOf

fun deviceRuntimeModule() = module(createdAtStart = true) {
    singleOf(::DeviceRuntime)
}
