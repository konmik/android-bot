package com.zoffl.android.bot.di

import com.zoffl.android.bot.gateway.device.AndroidKeyguard
import com.zoffl.android.bot.gateway.device.HiddenAppProcessLock
import com.zoffl.android.bot.gateway.device.HiddenAppSocketTransport
import com.zoffl.android.bot.gateway.device.HiddenGestureCanceller
import com.zoffl.android.bot.gateway.device.HiddenInputFocus
import com.zoffl.android.bot.gateway.device.HiddenInputProviderGateway
import com.zoffl.android.bot.gateway.device.HiddenPreviewProviderGateway
import com.zoffl.android.bot.gateway.device.HiddenShell
import com.zoffl.android.bot.gateway.device.HiddenTasks
import com.zoffl.android.bot.gateway.device.HiddenVirtualDisplayGateway
import com.zoffl.android.bot.gateway.device.InstalledApps
import com.zoffl.android.bot.gateway.device.ScreenUnlock
import com.zoffl.android.bot.service.device.HiddenAppCommandExecutor
import com.zoffl.android.bot.service.device.HiddenAppService
import com.zoffl.android.bot.service.device.HiddenAppUnlockHandler
import com.zoffl.android.bot.service.device.HiddenInputController
import com.zoffl.android.bot.service.device.HiddenTextInputController
import com.zoffl.android.bot.stateful.device.HiddenAppOwners
import com.zoffl.android.bot.stateful.device.HiddenDisplaySession
import com.zoffl.android.bot.stateful.device.HiddenPreviewSession
import org.koin.core.module.dsl.singleOf
import org.koin.dsl.module

fun privilegedModule() = module {
    includes(coroutineModule())
    singleOf(::HiddenAppOwners)
    singleOf(::HiddenAppProcessLock)
    singleOf(::HiddenAppSocketTransport)
    singleOf(::HiddenShell)
    singleOf(::HiddenTasks)
    singleOf(::HiddenInputFocus)
    singleOf(::HiddenGestureCanceller)
    singleOf(::HiddenPreviewProviderGateway)
    singleOf(::HiddenVirtualDisplayGateway)
    singleOf(::HiddenInputProviderGateway)
    singleOf(::InstalledApps)
    singleOf(::HiddenDisplaySession)
    singleOf(::HiddenPreviewSession)
    singleOf(::HiddenInputController)
    singleOf(::HiddenTextInputController)
    singleOf(::AndroidKeyguard)
    singleOf(::ScreenUnlock)
    singleOf(::HiddenAppUnlockHandler)
    singleOf(::HiddenAppCommandExecutor)
    singleOf(::HiddenAppService)
}
