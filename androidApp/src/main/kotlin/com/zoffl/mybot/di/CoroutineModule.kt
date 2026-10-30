package com.zoffl.mybot.di

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import org.koin.core.module.dsl.singleOf
import org.koin.dsl.module

fun coroutineModule() = module {
    singleOf(::createIoDispatcher)
}

private fun createIoDispatcher(): CoroutineDispatcher = Dispatchers.IO
