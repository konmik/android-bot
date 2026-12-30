package com.zoffl.android.bot.di

import com.zoffl.android.bot.util.AppDispatchers
import org.koin.core.module.dsl.singleOf
import org.koin.dsl.module

fun coroutineModule() = module {
    singleOf(::AppDispatchers)
}
