package com.zoffl.mybot.app.di

import com.zoffl.mybot.app.gateway.PiRuntimeInstaller
import com.zoffl.mybot.app.gateway.pi.PiCommandClient
import com.zoffl.mybot.app.gateway.pi.PiGateway
import com.zoffl.mybot.app.gateway.pi.PiHostProcess
import com.zoffl.mybot.app.gateway.pi.PiHostStatusStore
import com.zoffl.mybot.app.gateway.pi.PiProcessNotificationTracker
import com.zoffl.mybot.app.gateway.pi.PiProcessService
import com.zoffl.mybot.app.gateway.pi.PiServiceConnection
import com.zoffl.mybot.app.stateful.ChatSessionRepository
import com.zoffl.mybot.app.stateful.ProjectStore
import com.zoffl.mybot.app.ui.chat.ChatViewModel
import com.zoffl.mybot.app.ui.projects.ProjectsViewModel
import com.zoffl.mybot.app.util.AppDispatchers
import org.koin.core.module.dsl.factoryOf
import org.koin.core.module.dsl.singleOf
import org.koin.core.module.dsl.viewModelOf
import org.koin.dsl.module

fun appModule() = module {
    includes(piGatewayModule())
    singleOf(::AppDispatchers)
    singleOf(::PiRuntimeInstaller)
    singleOf(::ProjectStore)
    singleOf(::ChatSessionRepository)
    viewModelOf(::ProjectsViewModel)
    viewModelOf(::ChatViewModel)
}

private fun piGatewayModule() = module(createdAtStart = true) {
    singleOf(::PiServiceConnection)
    singleOf(::PiCommandClient)
    singleOf(::PiGateway)
}

fun piServiceModule() = module {
    singleOf(::AppDispatchers)
    singleOf(::PiRuntimeInstaller)
    singleOf(::PiHostProcess)
    singleOf(::PiHostStatusStore)
    singleOf(::PiProcessNotificationTracker)
    factoryOf(::PiProcessService)
}
