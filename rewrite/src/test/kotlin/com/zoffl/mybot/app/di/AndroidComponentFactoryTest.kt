package com.zoffl.mybot.app.di

import android.app.Application
import android.app.Service
import android.content.Intent
import android.os.IBinder
import com.zoffl.mybot.app.gateway.pi.PiHostProcess
import com.zoffl.mybot.app.gateway.pi.PiHostStatusStore
import com.zoffl.mybot.app.gateway.pi.PiProcessNotificationTracker
import com.zoffl.mybot.app.gateway.pi.PiProcessService
import com.zoffl.mybot.app.gateway.pi.PiServiceConnection
import com.zoffl.mybot.app.MainActivity
import com.zoffl.mybot.app.util.AppDispatchers
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.core.module.dsl.factoryOf
import org.koin.dsl.module
import org.koin.mp.KoinPlatform
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

class PlainTestService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AndroidComponentFactoryTest {
    @After
    fun tearDown() {
        stopKoin()
    }

    @Test
    fun instantiatesPiProcessServiceAsFreshFactoryFromKoinAndDelegatesOtherServices() {
        val hostProcess = mockk<PiHostProcess>(relaxed = true)
        val hostStatus = PiHostStatusStore()
        val tracker = PiProcessNotificationTracker(hostStatus)
        val dispatchers = AppDispatchers()
        val connection = mockk<PiServiceConnection>(relaxed = true)
        startKoin {
            modules(
                module {
                    factoryOf(::PiProcessService)
                },
            )
        }
        KoinPlatform.getKoin().declare(hostProcess)
        KoinPlatform.getKoin().declare(hostStatus)
        KoinPlatform.getKoin().declare(tracker)
        KoinPlatform.getKoin().declare(dispatchers)
        KoinPlatform.getKoin().declare(connection)

        val factory = AndroidComponentFactory()
        val loader = javaClass.classLoader!!

        val firstService = factory.instantiateService(loader, PiProcessService::class.java.name, Intent())
        val secondService = factory.instantiateService(loader, PiProcessService::class.java.name, Intent())
        assertTrue(firstService is PiProcessService)
        assertNotSame(firstService, secondService)
        assertTrue(factory.instantiateService(loader, PlainTestService::class.java.name, Intent()) is PlainTestService)
        assertTrue(factory.instantiateActivity(loader, MainActivity::class.java.name, Intent()) is MainActivity)
    }
}
