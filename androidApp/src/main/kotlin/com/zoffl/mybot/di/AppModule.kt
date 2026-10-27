package com.zoffl.mybot.di

import com.zoffl.mybot.AppUiVisibility
import org.koin.dsl.module
import org.koin.plugin.module.dsl.single

val appModule = module {
    single<AppUiVisibility>()
}
