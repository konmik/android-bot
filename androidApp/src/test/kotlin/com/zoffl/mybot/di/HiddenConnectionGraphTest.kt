package com.zoffl.mybot.di

import com.zoffl.mybot.stateful.device.AdbConnection
import com.zoffl.mybot.gateway.device.AdbInputLeases
import com.zoffl.mybot.stateful.device.HiddenAppConnection
import com.zoffl.mybot.gateway.device.HiddenApps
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
        val container = koinApplication {
            modules(deviceModule(), module { singleOf(::testDispatcher) })
        }
        try {
            val original = container.koin.get<AdbConnection>()
            assertSame(original, container.koin.get<HiddenAppConnection>())
            assertSame(container.koin.get<HiddenApps>(), container.koin.get<HiddenApps>())
            val replacement = AdbConnection(AdbInputLeases(), dispatcher)
            container.koin.declare(replacement, secondaryTypes = listOf(HiddenAppConnection::class), allowOverride = true)
            assertSame(replacement, container.koin.get<AdbConnection>())
            assertSame(replacement, container.koin.get<HiddenAppConnection>())
            container.koin.declare(original, secondaryTypes = listOf(HiddenAppConnection::class), allowOverride = true)
            assertSame(original, container.koin.get<AdbConnection>())
            assertSame(original, container.koin.get<HiddenAppConnection>())
        } finally { container.close() }
    }
}
