package com.zoffl.mybot.di

import android.app.Application
import android.app.Activity
import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.service.device.AdbInputMethod
import com.zoffl.mybot.service.device.AdbInputProvider
import com.zoffl.mybot.gateway.device.ScreenshotFrames
import com.zoffl.mybot.gateway.monitor.ProcessMonitor
import com.zoffl.mybot.gateway.monitor.DiskMonitor
import com.zoffl.mybot.gateway.monitor.DeviceSystemMonitor
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.schedule.ScheduleTasks
import com.zoffl.mybot.stateful.settings.ProviderModelsClient
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertEquals
import org.junit.Test
import org.koin.mp.KoinPlatform
import org.koin.android.ext.koin.androidContext
import org.koin.dsl.koinApplication
import com.zoffl.mybot.MainActivity
import com.zoffl.mybot.service.SessionService
import com.zoffl.mybot.service.schedule.ScheduleService
import com.zoffl.mybot.service.schedule.ScheduleReceiver
import com.zoffl.mybot.service.adb.AdbPairingService

class DependencyGraphTest {
    @Test
    fun frameworkFactoryPreservesConstructionOfOtherFrameworkComponents() {
        val factory = AndroidComponentFactory()
        val loader = javaClass.classLoader!!
        assertEquals(Application::class.java, factory.instantiateApplication(loader, Application::class.java.name).javaClass)
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            assertEquals(Activity::class.java, factory.instantiateActivity(loader, Activity::class.java.name, null).javaClass)
        }
        assertThrows(ClassNotFoundException::class.java) {
            factory.instantiateService(loader, "missing.Service", null)
        }
        assertThrows(ClassNotFoundException::class.java) {
            factory.instantiateProvider(loader, "missing.Provider")
        }
        assertThrows(ClassNotFoundException::class.java) {
            factory.instantiateReceiver(loader, "missing.Receiver", null)
        }
    }

    @Test
    fun frameworkFactoryConstructsComponentsWithTheirDependencies() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val factory = AndroidComponentFactory()
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            assertTrue(factory.instantiateActivity(app.classLoader, MainActivity::class.java.name, null) is MainActivity)
            val service = factory.instantiateService(app.classLoader, SessionService::class.java.name, null) as SessionService
            assertNull(service.onBind(Intent()))
            assertTrue(!service.state.value.available)
            assertTrue(factory.instantiateService(app.classLoader, AdbInputMethod::class.java.name, null) is AdbInputMethod)
            assertNotSame(factory.instantiateService(app.classLoader, AdbPairingService::class.java.name, null),
                factory.instantiateService(app.classLoader, AdbPairingService::class.java.name, null))
            assertTrue(factory.instantiateProvider(app.classLoader, AdbInputProvider::class.java.name) is AdbInputProvider)
            assertTrue(factory.instantiateService(app.classLoader, ScheduleService::class.java.name, null) is ScheduleService)
            assertTrue(factory.instantiateReceiver(app.classLoader, ScheduleReceiver::class.java.name, null) is ScheduleReceiver)
        }
    }

    @Test
    fun isolatedContainersOwnSeparateAppServices() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val first = koinApplication {
            androidContext(app)
            modules(sharedModule(), deviceModule())
        }
        try {
            val second = koinApplication {
                androidContext(app)
                modules(sharedModule(), deviceModule())
            }
            try {
                assertSame(first.koin.get<ProviderModelsClient>(), first.koin.get<ProviderModelsClient>())
                assertNotSame(first.koin.get<ProviderModelsClient>(), second.koin.get<ProviderModelsClient>())
                assertSame(first.koin.get<ProcessMonitor>(), first.koin.get<ProcessMonitor>())
                assertNotSame(first.koin.get<ProcessMonitor>(), second.koin.get<ProcessMonitor>())
                assertSame(first.koin.get<DiskMonitor>(), first.koin.get<DiskMonitor>())
                assertNotSame(first.koin.get<DiskMonitor>(), second.koin.get<DiskMonitor>())
                assertSame(first.koin.get<DeviceSystemMonitor>(), first.koin.get<DeviceSystemMonitor>())
                assertNotSame(first.koin.get<DeviceSystemMonitor>(), second.koin.get<DeviceSystemMonitor>())
            } finally {
                second.close()
            }
        } finally {
            first.close()
        }
    }

    @Test
    fun appServicesAreSharedWithinTheirContainer() {
        val koin = KoinPlatform.getKoin()
        val projects = koin.get<ProjectChats>()
        val schedules = koin.get<ScheduleTasks>()
        assertSame(projects, koin.get<ProjectChats>())
        assertSame(schedules, koin.get<ScheduleTasks>())
        assertSame(koin.get<ScreenshotFrames>(), koin.get<ScreenshotFrames>())
        val providers = koin.get<ProviderModelsClient>()
        assertSame(providers, koin.get<ProviderModelsClient>())
    }
}
