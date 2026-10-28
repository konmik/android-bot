package com.zoffl.mybot.di

import android.app.Application
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.ui.AppStateService
import com.zoffl.mybot.device.ScreenshotFrames
import com.zoffl.mybot.monitor.ProcessMonitor
import com.zoffl.mybot.projects.ProjectSessions
import com.zoffl.mybot.schedule.ScheduleTasks
import com.zoffl.mybot.settings.ProviderClientContext
import com.zoffl.mybot.settings.ProviderContext
import com.zoffl.mybot.settings.ProviderModelsClient
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test
import org.koin.core.parameter.parametersOf
import org.koin.mp.KoinPlatform
import org.koin.android.ext.koin.androidContext
import org.koin.dsl.koinApplication

class DependencyGraphTest {
    @Test
    fun isolatedContainersOwnSeparateAppServices() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val first = koinApplication {
            androidContext(app)
            modules(sharedModule(koin), deviceModule())
        }
        try {
            val second = koinApplication {
                androidContext(app)
                modules(sharedModule(koin), deviceModule())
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
        val context = ProviderClientContext { ProviderContext() }
        val first = koin.get<ProviderModelsClient> { parametersOf(context) }
        try {
            val second = koin.get<ProviderModelsClient> { parametersOf(context) }
            try {
                assertNotSame(first, second)
            } finally {
                second.close()
            }
        } finally {
            first.close()
        }
    }
}
