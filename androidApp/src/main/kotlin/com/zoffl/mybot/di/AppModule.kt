package com.zoffl.mybot.di

import com.zoffl.mybot.AppUiVisibility
import org.koin.dsl.module
import org.koin.core.module.dsl.singleOf

val appModule = module {
    singleOf(::AppUiVisibility)
}
