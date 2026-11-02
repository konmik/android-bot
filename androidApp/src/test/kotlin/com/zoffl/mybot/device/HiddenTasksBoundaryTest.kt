package com.zoffl.mybot.device

import android.app.Application
import com.zoffl.mybot.result.assertFailure
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import com.zoffl.mybot.gateway.device.HiddenTasks

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [37], application = HiddenTasksBoundaryTest.NativeApplication::class,
    shadows = [HiddenTasksBoundaryTest.NativeTaskManager::class])
class HiddenTasksBoundaryTest {
    @Test
    fun aMissingTaskServiceCannotCreateAController() {
        assertEquals("adb_failed", HiddenTasks.create().assertFailure().code)
    }

    @Test
    fun aDeniedTaskServiceReturnsAFailureInsteadOfThrowing() {
        (RuntimeEnvironment.getApplication() as NativeApplication).denied = true
        assertEquals("adb_failed", HiddenTasks.create().assertFailure().code)
    }

    class NativeApplication : Application() {
        var denied = false
    }

    @Implements(className = "android.app.ActivityTaskManager")
    class NativeTaskManager {
        companion object {
            @JvmStatic
            @Implementation
            fun getService(): Any? {
                if ((RuntimeEnvironment.getApplication() as NativeApplication).denied) throw SecurityException("Native task access was denied")
                return null
            }
        }
    }
}
