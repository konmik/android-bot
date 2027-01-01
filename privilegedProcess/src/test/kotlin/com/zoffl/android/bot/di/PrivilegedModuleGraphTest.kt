package com.zoffl.android.bot.di

import android.app.Application
import android.content.Context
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
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class, sdk = [34])
class PrivilegedModuleGraphTest {
    @Test
    fun privilegedModuleResolvesAllSingletons() {
        val context = mockk<Context>(relaxed = true)
        val container = startKoin {
            androidContext(context)
            modules(privilegedModule())
        }
        try {
            val koin = container.koin
            assertSame(koin.get<HiddenAppOwners>(), koin.get<HiddenAppOwners>())
            assertSame(koin.get<HiddenAppProcessLock>(), koin.get<HiddenAppProcessLock>())
            assertSame(koin.get<HiddenAppSocketTransport>(), koin.get<HiddenAppSocketTransport>())
            assertSame(koin.get<HiddenShell>(), koin.get<HiddenShell>())
            assertSame(koin.get<HiddenTasks>(), koin.get<HiddenTasks>())
            assertSame(koin.get<HiddenGestureCanceller>(), koin.get<HiddenGestureCanceller>())
            assertSame(koin.get<HiddenDeviceInputGateway>(), koin.get<HiddenDeviceInputGateway>())
            assertSame(koin.get<HiddenInputMethodGateway>(), koin.get<HiddenInputMethodGateway>())
            assertSame(koin.get<HiddenPreviewProviderGateway>(), koin.get<HiddenPreviewProviderGateway>())
            assertSame(koin.get<HiddenVirtualDisplayGateway>(), koin.get<HiddenVirtualDisplayGateway>())
            assertSame(koin.get<HiddenVirtualTextInputGateway>(), koin.get<HiddenVirtualTextInputGateway>())
            assertSame(koin.get<HiddenInputProviderGateway>(), koin.get<HiddenInputProviderGateway>())
            assertSame(koin.get<InstalledApps>(), koin.get<InstalledApps>())
            assertSame(koin.get<HiddenDisplaySession>(), koin.get<HiddenDisplaySession>())
            assertSame(koin.get<HiddenPreviewSession>(), koin.get<HiddenPreviewSession>())
            assertSame(koin.get<HiddenInputHandler>(), koin.get<HiddenInputHandler>())
            assertSame(koin.get<HiddenTextInputHandler>(), koin.get<HiddenTextInputHandler>())
            assertSame(koin.get<AndroidKeyguard>(), koin.get<AndroidKeyguard>())
            assertSame(koin.get<ScreenUnlock>(), koin.get<ScreenUnlock>())
            assertSame(koin.get<HiddenAppUnlockHandler>(), koin.get<HiddenAppUnlockHandler>())
            assertSame(koin.get<HiddenAppCommandHandler>(), koin.get<HiddenAppCommandHandler>())
            assertSame(koin.get<HiddenAppRecoveryHandler>(), koin.get<HiddenAppRecoveryHandler>())
            assertSame(koin.get<HiddenAppHandler>(), koin.get<HiddenAppHandler>())
        } finally {
            runBlocking {
                container.koin.get<HiddenPreviewSession>().close()
                container.koin.get<HiddenDisplaySession>().close()
            }
            stopKoin()
        }
    }
}
