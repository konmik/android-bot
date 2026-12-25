package com.zoffl.android.bot.di

import android.app.Application
import android.app.Activity
import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.android.bot.AdbInputMethod
import com.zoffl.android.bot.AdbInputProvider
import com.zoffl.android.bot.AdbPairingService
import com.zoffl.android.bot.AndroidComponentFactory
import com.zoffl.android.bot.MainActivity
import com.zoffl.android.bot.PreviewFrameProvider
import com.zoffl.android.bot.ScheduleService
import com.zoffl.android.bot.SessionService
import com.zoffl.android.bot.SystemEventReceiver
import com.zoffl.android.bot.gateway.device.ScreenshotFrames
import com.zoffl.android.bot.gateway.monitor.DeviceSystemMonitor
import com.zoffl.android.bot.stateful.projects.ProjectChats
import com.zoffl.android.bot.stateful.schedule.ScheduleTasks
import com.zoffl.android.bot.stateful.settings.ProviderModelsClient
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
            assertTrue(factory.instantiateService(app.classLoader, AdbInputMethod::class.java.name, null) is AdbInputMethod)
            assertNotSame(factory.instantiateService(app.classLoader, AdbPairingService::class.java.name, null),
                factory.instantiateService(app.classLoader, AdbPairingService::class.java.name, null))
            val firstProvider = factory.instantiateProvider(app.classLoader, AdbInputProvider::class.java.name)
            val secondProvider = factory.instantiateProvider(app.classLoader, AdbInputProvider::class.java.name)
            assertTrue(firstProvider is AdbInputProvider)
            assertNotSame(firstProvider, secondProvider)
            val firstPreviewProvider = factory.instantiateProvider(app.classLoader, PreviewFrameProvider::class.java.name)
            val secondPreviewProvider = factory.instantiateProvider(app.classLoader, PreviewFrameProvider::class.java.name)
            assertTrue(firstPreviewProvider is PreviewFrameProvider)
            assertNotSame(firstPreviewProvider, secondPreviewProvider)
            assertTrue(factory.instantiateService(app.classLoader, ScheduleService::class.java.name, null) is ScheduleService)
            assertTrue(factory.instantiateReceiver(app.classLoader, SystemEventReceiver::class.java.name, null) is SystemEventReceiver)
        }
    }

    @Test
    fun isolatedContainersOwnSeparateAppServices() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val first = koinApplication {
            androidContext(app)
            modules(sharedModule(), deviceModule())
        }
        var failure: Throwable? = null
        try {
            val second = koinApplication {
                androidContext(app)
                modules(sharedModule(), deviceModule())
            }
            try {
                assertSame(first.koin.get<ProviderModelsClient>(), first.koin.get<ProviderModelsClient>())
                assertNotSame(first.koin.get<ProviderModelsClient>(), second.koin.get<ProviderModelsClient>())
                assertSame(first.koin.get<DeviceSystemMonitor>(), first.koin.get<DeviceSystemMonitor>())
                assertNotSame(first.koin.get<DeviceSystemMonitor>(), second.koin.get<DeviceSystemMonitor>())
            } catch (error: Throwable) {
                failure = error
                throw error
            } finally {
                closePreservingFailure(failure) { second.close() }
            }
        } catch (error: Throwable) {
            if (failure == null) failure = error
            throw error
        } finally {
            closePreservingFailure(failure) { first.close() }
        }
    }

    private fun closePreservingFailure(primary: Throwable?, close: () -> Unit) {
        try {
            close()
        } catch (cleanup: Throwable) {
            if (primary != null) primary.addSuppressed(cleanup) else throw cleanup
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
