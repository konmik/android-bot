package com.zoffl.mybot.app

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import com.zoffl.mybot.app.gateway.pi.PiGateway
import com.zoffl.mybot.app.gateway.pi.PiHostProcess
import com.zoffl.mybot.app.gateway.pi.PiHostStatusStore
import com.zoffl.mybot.app.gateway.pi.PiProcessNotificationTracker
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.stopKoin
import org.koin.mp.KoinPlatform
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BotApplicationTest {
    @After
    fun tearDown() {
        stopKoin()
        unmockkStatic(Application::class)
    }

    @Test
    fun identifiesPiProcessBySuffix() {
        assertTrue(isPiProcess("com.zoffl.mybot.app:pi"))
        assertTrue(isPiProcess(":pi"))
        assertFalse(isPiProcess("com.zoffl.mybot.app"))
        assertFalse(isPiProcess("com.zoffl.mybot.app:other"))
        assertFalse(isPiProcess(null))
    }

    @Test
    fun startsMainAppModuleInMainProcess() {
        mockkStatic(Application::class)
        every { Application.getProcessName() } returns "com.zoffl.mybot.app"

        createApplication()

        assertNotNull(KoinPlatform.getKoin().getOrNull<PiGateway>())
        assertNull(KoinPlatform.getKoin().getOrNull<PiHostProcess>())
    }

    @Test
    fun startsPiServiceModuleInPiProcess() {
        mockkStatic(Application::class)
        every { Application.getProcessName() } returns "com.zoffl.mybot.app:pi"

        createApplication()

        assertNotNull(KoinPlatform.getKoin().getOrNull<PiHostProcess>())
        assertNotNull(KoinPlatform.getKoin().getOrNull<PiHostStatusStore>())
        assertNotNull(KoinPlatform.getKoin().getOrNull<PiProcessNotificationTracker>())
        assertNull(KoinPlatform.getKoin().getOrNull<PiGateway>())
    }

    private fun createApplication(): BotApplication {
        val app = BotApplication()
        val attach = ContextWrapper::class.java.getDeclaredMethod("attachBaseContext", Context::class.java)
        attach.isAccessible = true
        attach.invoke(app, RuntimeEnvironment.getApplication())
        app.onCreate()
        return app
    }
}
