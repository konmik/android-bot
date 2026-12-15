package com.zoffl.mybot.di

import kotlinx.coroutines.CoroutineDispatcher
import org.koin.core.module.dsl.bind
import org.koin.core.module.dsl.singleOf
import org.koin.dsl.module

fun coroutineModule() = module {
    singleOf(::IoDispatcher) { bind<CoroutineDispatcher>() }
    singleOf(::MainDispatcher)
}
