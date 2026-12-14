package com.zoffl.mybot.device

import com.zoffl.mybot.service.device.AdbInputProvider

import android.app.Application
import android.os.Looper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowBinder
import com.zoffl.mybot.stateful.device.AdbInputLeases
import com.zoffl.mybot.stateful.device.AdbInputSession

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class AdbInputProviderTest {
    @Test
    fun startupResolvesInputOnceAndGenerationReadsDoNotWaitForTheMainThread() {
        var resolutions = 0
        val leases = AdbInputLeases()
        val session = AdbInputSession(leases)
        val provider = AdbInputProvider({ resolutions++; session }, { leases })
        assertTrue(provider.onCreate())
        assertEquals(0, resolutions)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, resolutions)
        ShadowBinder.setCallingUid(2000)
        Thread.currentThread().interrupt()
        try {
            repeat(2) {
                assertEquals(0L, provider.call("generation", null, null).getLong("generation", -1))
                assertTrue(Thread.currentThread().isInterrupted)
            }
            assertEquals(1, resolutions)
        } finally { Thread.interrupted() }
    }
}
