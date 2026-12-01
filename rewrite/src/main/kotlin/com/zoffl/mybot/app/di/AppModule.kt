package com.zoffl.mybot.app.di

import com.zoffl.mybot.app.gateway.PiHostProcess
import com.zoffl.mybot.app.gateway.PiRpcClient
import com.zoffl.mybot.app.gateway.PiRuntimeInstaller
import com.zoffl.mybot.app.gateway.ProjectStorage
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
    singleOf(::ProjectStorage)
    singleOf(::ProjectStore)
    singleOf(::PiHostProcess)
    singleOf(::PiRpcClient)
    singleOf(::PiSessionStore)
    singleOf(::ChatSessionRegistry)
    viewModelOf(::ProjectsViewModel)
    viewModelOf(::ChatViewModel)
}

private fun piRuntimeModule() = module(createdAtStart = true) {
    singleOf(::PiRuntimeInstaller)
}
