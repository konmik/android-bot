package com.zoffl.android.bot.di

import com.zoffl.android.bot.gateway.device.AndroidKeyguard
import com.zoffl.android.bot.gateway.device.HiddenAppProcessLock
import com.zoffl.android.bot.gateway.device.HiddenAppSocketTransport
import com.zoffl.android.bot.gateway.device.HiddenDeviceInputGateway
import com.zoffl.android.bot.gateway.device.HiddenGestureCanceller
import com.zoffl.android.bot.gateway.device.HiddenInputMethodGateway
import com.zoffl.android.bot.gateway.device.HiddenInputProviderGateway
import com.zoffl.android.bot.gateway.device.HiddenPreviewProviderGateway
import com.zoffl.android.bot.gateway.device.HiddenShell
import com.zoffl.android.bot.gateway.device.HiddenTasks
import com.zoffl.android.bot.gateway.device.HiddenVirtualDisplayGateway
import com.zoffl.android.bot.gateway.device.HiddenVirtualTextInputGateway
import com.zoffl.android.bot.gateway.device.InstalledApps
import com.zoffl.android.bot.gateway.device.ScreenUnlock
import com.zoffl.android.bot.handler.device.HiddenAppCommandHandler
import com.zoffl.android.bot.handler.device.HiddenAppHandler
import com.zoffl.android.bot.handler.device.HiddenAppRecoveryHandler
import com.zoffl.android.bot.handler.device.HiddenAppUnlockHandler
import com.zoffl.android.bot.handler.device.HiddenInputHandler
import com.zoffl.android.bot.handler.device.HiddenTextInputHandler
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
    singleOf(::HiddenGestureCanceller)
    singleOf(::HiddenDeviceInputGateway)
    singleOf(::HiddenInputMethodGateway)
    singleOf(::HiddenPreviewProviderGateway)
    singleOf(::HiddenVirtualDisplayGateway)
    singleOf(::HiddenVirtualTextInputGateway)
    singleOf(::HiddenInputProviderGateway)
    singleOf(::InstalledApps)
    singleOf(::HiddenDisplaySession)
    singleOf(::HiddenPreviewSession)
    singleOf(::HiddenInputHandler)
    singleOf(::HiddenTextInputHandler)
    singleOf(::AndroidKeyguard)
    singleOf(::ScreenUnlock)
    singleOf(::HiddenAppUnlockHandler)
    singleOf(::HiddenAppCommandHandler)
    singleOf(::HiddenAppRecoveryHandler)
    singleOf(::HiddenAppHandler)
}
