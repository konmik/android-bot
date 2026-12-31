package com.zoffl.android.bot.device

import android.app.Application
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.device.HiddenShell
import com.zoffl.android.bot.gateway.device.HiddenTasks
import com.zoffl.android.bot.result.assertFailure
import io.mockk.mockk
import io.mockk.unmockkStatic
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [37], application = HiddenTasksBoundaryTest.NativeApplication::class)
class HiddenTasksBoundaryTest {
    @Before
    fun mockNativeServiceAccess() {
        mockNativeStatic("android.app.ActivityTaskManager", "getService") {
            if ((RuntimeEnvironment.getApplication() as NativeApplication).denied) throw SecurityException("Native task access was denied")
            return@mockNativeStatic null
        }
    }

    @After
    fun releaseNativeServiceMocks() {
        unmockkStatic(Class.forName("android.app.ActivityTaskManager").kotlin)
    }

    private val app get() = RuntimeEnvironment.getApplication() as NativeApplication

    @Test
    fun aMissingTaskServiceCannotCreateAController() = runTest {
        val tasks = HiddenTasks(app, mockk<HiddenShell>(relaxed = true), mockDispatchers(StandardTestDispatcher(testScheduler)))
        assertEquals("adb_failed", tasks.initialize().assertFailure().code)
        assertEquals("adb_failed", tasks.removeTasksOnDisplay(2).assertFailure().code)
    }

    @Test
    fun aDeniedTaskServiceReturnsAFailureInsteadOfThrowing() = runTest {
        app.denied = true
        val tasks = HiddenTasks(app, mockk<HiddenShell>(relaxed = true), mockDispatchers(StandardTestDispatcher(testScheduler)))
        assertEquals("adb_failed", tasks.initialize().assertFailure().code)
    }

    class NativeApplication : Application() {
        var denied = false
    }
}
