package com.zoffl.mybot.di

import android.app.Application
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.ui.AppStateService
import com.zoffl.mybot.device.ScreenshotFrames
import com.zoffl.mybot.monitor.ProcessMonitor
import com.zoffl.mybot.projects.ProjectSessions
import com.zoffl.mybot.schedule.ScheduleTasks
import com.zoffl.mybot.settings.ProviderSessions
import com.zoffl.mybot.result.assertSuccess
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Assert.assertSame
import org.junit.Test
import org.koin.mp.KoinPlatform
import org.koin.android.ext.koin.androidContext
import org.koin.dsl.koinApplication
import com.zoffl.mybot.MainActivity
import com.zoffl.mybot.SessionService
import com.zoffl.mybot.schedule.ScheduleService
import com.zoffl.mybot.schedule.ScheduleReceiver
import com.zoffl.mybot.MyBotApplication
import com.zoffl.mybot.AppUiVisibility

class DependencyGraphTest {
    @Test
    fun frameworkFactoryConstructsComponentsWithTheirDependencies() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        val factory = AndroidComponentFactory()
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            assertTrue(factory.instantiateActivity(app.classLoader, MainActivity::class.java.name, null) is MainActivity)
            assertTrue(factory.instantiateService(app.classLoader, SessionService::class.java.name, null) is SessionService)
            assertTrue(factory.instantiateService(app.classLoader, ScheduleService::class.java.name, null) is ScheduleService)
            assertTrue(factory.instantiateReceiver(app.classLoader, ScheduleReceiver::class.java.name, null) is ScheduleReceiver)
        }
    }

    @Test
    fun applicationAndServicesShareTheirVisibilityObserver() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as MyBotApplication
        assertSame(app.uiVisibility, KoinPlatform.getKoin().get<AppUiVisibility>())
    }

    @Test
    fun isolatedContainersOwnSeparateAppServices() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val first = koinApplication {
            androidContext(app)
            modules(sharedModule(), deviceModule(), appModule)
        }
        try {
            val second = koinApplication {
                androidContext(app)
                modules(sharedModule(), deviceModule(), appModule)
            }
            try {
                assertSame(first.koin.get<AppStateService>(), first.koin.get<AppStateService>())
                assertNotSame(first.koin.get<AppStateService>(), second.koin.get<AppStateService>())
                assertSame(first.koin.get<ProcessMonitor>(), first.koin.get<ProcessMonitor>())
                assertNotSame(first.koin.get<ProcessMonitor>(), second.koin.get<ProcessMonitor>())
            } finally {
                second.close()
            }
        } finally {
            first.close()
        }
    }

    @Test
    fun appServicesAreSharedAndClientResourcesAreIndependent() {
        val koin = KoinPlatform.getKoin()
        val projects = koin.get<ProjectSessions>()
        val schedules = koin.get<ScheduleTasks>()
        assertSame(projects, koin.get<ProjectSessions>())
        assertSame(schedules, koin.get<ScheduleTasks>())
        assertNotSame(koin.get<ScreenshotFrames>(), koin.get<ScreenshotFrames>())
        val providers = koin.get<ProviderSessions>()
        assertSame(providers, koin.get<ProviderSessions>())
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val first = providers.open().assertSuccess()
            try {
                val second = providers.open().assertSuccess()
                try { assertNotSame(first, second) }
                finally { second.close() }
            } finally { first.close() }
        }
    }
}
