package com.zoffl.android.bot.device

import org.junit.After
import org.junit.Before
import io.mockk.unmockkStatic
import android.app.Application
import com.zoffl.android.bot.result.assertFailure
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import com.zoffl.android.bot.gateway.device.HiddenTasks
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [37], application = HiddenTasksBoundaryTest.NativeApplication::class)
class HiddenTasksBoundaryTest {
    @Before
    fun mockNativeServiceAccess() {
        mockNativeStatic("android.app.ActivityTaskManager", "getService") { if ((RuntimeEnvironment.getApplication() as NativeApplication).denied) throw SecurityException("Native task access was denied")
                return@mockNativeStatic null }
    }

    @After
    fun releaseNativeServiceMocks() {
        unmockkStatic(Class.forName("android.app.ActivityTaskManager").kotlin)
    }

    @Test
    fun aMissingTaskServiceCannotCreateAController() = runTest {
        assertEquals("adb_failed", HiddenTasks.create(StandardTestDispatcher(testScheduler)).assertFailure().code)
    }

    @Test
    fun aDeniedTaskServiceReturnsAFailureInsteadOfThrowing() = runTest {
        (RuntimeEnvironment.getApplication() as NativeApplication).denied = true
        assertEquals("adb_failed", HiddenTasks.create(StandardTestDispatcher(testScheduler)).assertFailure().code)
    }

    class NativeApplication : Application() {
        var denied = false
    }


}
