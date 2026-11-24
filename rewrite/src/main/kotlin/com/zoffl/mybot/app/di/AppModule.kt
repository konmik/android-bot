package com.zoffl.mybot.app.di

import com.zoffl.mybot.app.gateway.PiGateway
import com.zoffl.mybot.app.gateway.PiHost
import com.zoffl.mybot.app.gateway.PiRpcConnection
import com.zoffl.mybot.app.gateway.PiRuntimeInstaller
import com.zoffl.mybot.app.gateway.ProjectStorage
import com.zoffl.mybot.app.stateful.session.SessionRegistry
import com.zoffl.mybot.app.ui.projects.ProjectsViewModel
import com.zoffl.mybot.app.util.AppDispatchers
import org.koin.core.module.dsl.singleOf
import org.koin.core.module.dsl.viewModelOf
import org.koin.dsl.module

fun appModule() = module {
    includes(piRuntimeModule())
    singleOf(::AppDispatchers)
    singleOf(::ProjectStorage)
    singleOf(::PiHost)
    singleOf(::PiRpcConnection)
    singleOf(::PiGateway)
    singleOf(::SessionRegistry)
    viewModelOf(::ProjectsViewModel)
}

private fun piRuntimeModule() = module(createdAtStart = true) {
    singleOf(::PiRuntimeInstaller)
}
