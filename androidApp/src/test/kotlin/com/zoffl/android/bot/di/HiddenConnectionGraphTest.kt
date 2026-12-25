package com.zoffl.android.bot.di

import android.content.Context
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.device.AdbIdentityStore
import com.zoffl.android.bot.gateway.device.AdbTransport
import com.zoffl.android.bot.gateway.device.HiddenApps
import com.zoffl.android.bot.stateful.device.AdbConnection
import com.zoffl.android.bot.util.AppDispatchers
import io.mockk.mockk
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertSame
import org.junit.Test
import org.koin.core.module.dsl.singleOf
import org.koin.dsl.koinApplication
import org.koin.dsl.module

class HiddenConnectionGraphTest {
    @Test
    fun theInterfaceUsesTheSameSingletonAndFollowsTestOverridesAndRestoration() = runTest {
        val dispatchers = mockDispatchers(StandardTestDispatcher(testScheduler))
        fun testDispatchers(): AppDispatchers = dispatchers
        val context = mockk<Context>()
        fun testContext(): Context = context
        val container = koinApplication {
            modules(deviceModule(), module { singleOf(::testDispatchers); singleOf(::testContext) })
        }
        try {
            val original = container.koin.get<AdbConnection>()
            assertSame(original, container.koin.get<AdbConnection>())
            assertSame(container.koin.get<AdbTransport>(), container.koin.get<AdbTransport>())
            assertSame(container.koin.get<HiddenApps>(), container.koin.get<HiddenApps>())
            val replacement = AdbConnection(AdbTransport(context, AdbIdentityStore(context, dispatchers), dispatchers), dispatchers)
            container.koin.declare(replacement, secondaryTypes = listOf(AdbConnection::class), allowOverride = true)
            assertSame(replacement, container.koin.get<AdbConnection>())
            container.koin.declare(original, secondaryTypes = listOf(AdbConnection::class), allowOverride = true)
            assertSame(original, container.koin.get<AdbConnection>())
        } finally { container.close() }
    }
}
