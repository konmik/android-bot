package com.zoffl.mybot.device

import io.mockk.every
import org.junit.After
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import android.app.Application
import com.zoffl.mybot.result.assertFailure
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import com.zoffl.mybot.gateway.device.ScreenUnlock

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ScreenUnlockFailureTest {
    @After
    fun releaseNativeServiceMock() { unmockkStatic(Class.forName("android.os.ServiceManager").kotlin) }

    @Test
    fun unavailableNativeServiceReportsInitializationAndClearsCredentials() {
        val type = Class.forName("android.os.ServiceManager")
        mockkStatic(type.kotlin)
        val lookup = type.getMethod("getService", String::class.java)
        every { lookup.invoke(null, "trust") } throws SecurityException("trust unavailable")
        val secret = "1234".toCharArray()
        val unlocker = ScreenUnlock(RuntimeEnvironment.getApplication(), AtomicBoolean())
        assertEquals("screen_unlock_failed", unlocker.unlock("Pin", secret).assertFailure().code)
        assertEquals("initialization", unlocker.stage())
        assertArrayEquals(CharArray(4), secret)
    }

}
