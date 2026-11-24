package com.zoffl.mybot.app.di

import com.zoffl.mybot.app.gateway.PiGateway
import com.zoffl.mybot.app.gateway.PiRuntimeInstaller
import com.zoffl.mybot.app.ui.home.HomeViewModel
import com.zoffl.mybot.app.util.AppDispatchers
import org.koin.core.module.dsl.singleOf
import org.koin.core.module.dsl.viewModelOf
import org.koin.dsl.module

fun appModule() = module {
    includes(piRuntimeModule())
    singleOf(::AppDispatchers)
    viewModelOf(::HomeViewModel)
}

private fun piRuntimeModule() = module(createdAtStart = true) {
    singleOf(::PiRuntimeInstaller)
    singleOf(::PiGateway)
}
