package com.zoffl.mybot.di

import android.content.Context
import io.mockk.mockk
import com.zoffl.mybot.gateway.device.AdbIdentityStore
import com.zoffl.mybot.gateway.device.AdbTransport
import com.zoffl.mybot.gateway.device.HiddenApps
import com.zoffl.mybot.stateful.device.AdbConnection
import kotlinx.coroutines.CoroutineDispatcher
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
        val dispatcher = StandardTestDispatcher(testScheduler)
        fun testDispatcher(): CoroutineDispatcher = dispatcher
        val context = mockk<Context>()
        fun testContext(): Context = context
        val container = koinApplication {
            modules(deviceModule(), module { singleOf(::testDispatcher); singleOf(::testContext) })
        }
        try {
            val original = container.koin.get<AdbConnection>()
            assertSame(original, container.koin.get<AdbConnection>())
            assertSame(container.koin.get<AdbTransport>(), container.koin.get<AdbTransport>())
            assertSame(container.koin.get<HiddenApps>(), container.koin.get<HiddenApps>())
            val replacement = AdbConnection(AdbTransport(context, AdbIdentityStore(context, dispatcher), dispatcher), dispatcher)
            container.koin.declare(replacement, secondaryTypes = listOf(AdbConnection::class), allowOverride = true)
            assertSame(replacement, container.koin.get<AdbConnection>())
            container.koin.declare(original, secondaryTypes = listOf(AdbConnection::class), allowOverride = true)
            assertSame(original, container.koin.get<AdbConnection>())
        } finally { container.close() }
    }
}
