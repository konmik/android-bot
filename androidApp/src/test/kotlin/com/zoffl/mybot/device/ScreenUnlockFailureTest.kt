package com.zoffl.mybot.device

import android.app.Application
import android.os.IBinder
import com.zoffl.mybot.result.assertFailure
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.shadows.ShadowServiceManager
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import com.zoffl.mybot.gateway.device.ScreenUnlock

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, shadows = [ScreenUnlockFailureTest.UnavailableServices::class])
class ScreenUnlockFailureTest {
    @Test
    fun unavailableNativeServiceReportsInitializationAndClearsCredentials() {
        val secret = "1234".toCharArray()
        val unlocker = ScreenUnlock(RuntimeEnvironment.getApplication(), AtomicBoolean())
        assertEquals("screen_unlock_failed", unlocker.unlock("Pin", secret).assertFailure().code)
        assertEquals("initialization", unlocker.stage())
        assertArrayEquals(CharArray(4), secret)
    }

    @Implements(className = "android.os.ServiceManager")
    class UnavailableServices : ShadowServiceManager() {
        companion object {
            @JvmStatic
            @Implementation(methodName = "getService")
            fun lookupService(name: String): IBinder? {
                if (name == "trust") throw SecurityException("trust unavailable")
                return ShadowServiceManager.getService(name)
            }
        }
    }
}
