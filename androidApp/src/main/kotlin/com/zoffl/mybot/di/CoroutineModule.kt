package com.zoffl.mybot.di

import com.zoffl.mybot.util.AppDispatchers
import org.koin.core.module.dsl.singleOf
import org.koin.dsl.module

fun coroutineModule() = module {
    singleOf(::AppDispatchers)
}
