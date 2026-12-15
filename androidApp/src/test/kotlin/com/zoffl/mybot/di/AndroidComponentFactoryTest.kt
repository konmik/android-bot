package com.zoffl.mybot.di

import android.app.Activity
import android.app.Application
import android.app.Service
import android.content.Intent
import android.os.IBinder
import com.zoffl.mybot.MainActivity
import com.zoffl.mybot.service.DeviceControlRecoveryReceiver
import com.zoffl.mybot.service.SessionService
import com.zoffl.mybot.service.adb.AdbPairingService
import com.zoffl.mybot.service.device.AdbInputMethod
import com.zoffl.mybot.service.device.AdbInputProvider
import com.zoffl.mybot.service.schedule.ScheduleReceiver
import com.zoffl.mybot.service.schedule.ScheduleService
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.mp.KoinPlatform
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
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
    fun instantiatesRegisteredComponentsFromKoinAndDelegatesOthers() {
        val app = RuntimeEnvironment.getApplication()
        startKoin {
            androidContext(app)
            modules(sharedModule(), deviceModule(), componentModule())
        }

        val factory = AndroidComponentFactory()
        val loader = javaClass.classLoader!!

        assertEquals(Application::class.java, factory.instantiateApplication(loader, Application::class.java.name).javaClass)
        assertTrue(factory.instantiateActivity(loader, MainActivity::class.java.name, Intent()) is MainActivity)
        assertEquals(Activity::class.java, factory.instantiateActivity(loader, Activity::class.java.name, null).javaClass)
        val firstSession = factory.instantiateService(loader, SessionService::class.java.name, Intent())
        val secondSession = factory.instantiateService(loader, SessionService::class.java.name, Intent())
        assertTrue(firstSession is SessionService)
        assertNotSame(firstSession, secondSession)
        assertTrue(factory.instantiateService(loader, AdbInputMethod::class.java.name, Intent()) is AdbInputMethod)
        assertTrue(factory.instantiateService(loader, AdbPairingService::class.java.name, Intent()) is AdbPairingService)
        assertTrue(factory.instantiateService(loader, ScheduleService::class.java.name, Intent()) is ScheduleService)
        assertTrue(factory.instantiateService(loader, PlainTestService::class.java.name, Intent()) is PlainTestService)
        assertTrue(factory.instantiateProvider(loader, AdbInputProvider::class.java.name) is AdbInputProvider)
        val firstRecovery = KoinPlatform.getKoin().get<DeviceControlRecoveryReceiver>()
        val secondRecovery = KoinPlatform.getKoin().get<DeviceControlRecoveryReceiver>()
        assertNotSame(firstRecovery, secondRecovery)
        val firstSchedule = KoinPlatform.getKoin().get<ScheduleReceiver>()
        val secondSchedule = KoinPlatform.getKoin().get<ScheduleReceiver>()
        assertNotSame(firstSchedule, secondSchedule)
    }
}
