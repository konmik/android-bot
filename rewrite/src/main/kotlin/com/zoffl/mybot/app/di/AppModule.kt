package com.zoffl.mybot.app.di

import com.zoffl.mybot.app.gateway.PiRuntimeInstaller
import com.zoffl.mybot.app.gateway.pi.PiGateway
import com.zoffl.mybot.app.gateway.pi.PiHostProcess
import com.zoffl.mybot.app.stateful.ChatSessionRegistry
import com.zoffl.mybot.app.stateful.PiSessionStore
import com.zoffl.mybot.app.stateful.ProjectStore
import com.zoffl.mybot.app.ui.chat.ChatViewModel
import com.zoffl.mybot.app.ui.projects.ProjectsViewModel
import com.zoffl.mybot.app.util.AppDispatchers
import org.koin.core.module.dsl.singleOf
import org.koin.core.module.dsl.viewModelOf
import org.koin.dsl.module

fun appModule() = module {
    includes(piRuntimeModule())
    singleOf(::AppDispatchers)
    singleOf(::ProjectStore)
    singleOf(::PiHostProcess)
    singleOf(::PiGateway)
    singleOf(::PiSessionStore)
    singleOf(::ChatSessionRegistry)
    viewModelOf(::ProjectsViewModel)
    viewModelOf(::ChatViewModel)
}

private fun piRuntimeModule() = module(createdAtStart = true) {
    singleOf(::PiRuntimeInstaller)
}
