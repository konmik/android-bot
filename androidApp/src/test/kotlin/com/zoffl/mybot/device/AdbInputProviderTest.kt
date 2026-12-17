package com.zoffl.mybot.device

import com.zoffl.mybot.fixtures.mockDispatchers
import android.app.Application
import com.zoffl.mybot.fixtures.mockAdbConnection
import com.zoffl.mybot.gateway.device.AdbInputRecoveryStore
import com.zoffl.mybot.gateway.device.PreviewSurfaceGateway
import com.zoffl.mybot.service.device.AdbInputProvider
import com.zoffl.mybot.stateful.device.AdbInputLeases
import com.zoffl.mybot.stateful.device.AdbInputSession
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowBinder

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class AdbInputProviderTest {
    @Test
    fun startupResolvesInputOnceAndGenerationReadsDoNotWaitForTheMainThread() {
        var resolutions = 0
        val dispatcher = Dispatchers.Unconfined
        val leases = AdbInputLeases(mockAdbConnection(), mockDispatchers(dispatcher))
        val session = AdbInputSession(leases, mockDispatchers(dispatcher))
        val store = AdbInputRecoveryStore(RuntimeEnvironment.getApplication(), mockDispatchers(dispatcher))
        val previewSurface = PreviewSurfaceGateway()
        val provider = AdbInputProvider(
            lazy { resolutions++; session },
            lazyOf(leases),
            lazyOf(store),
            lazyOf(mockDispatchers(dispatcher)),
            lazyOf(previewSurface),
        )
        assertTrue(provider.onCreate())
        assertEquals(0, resolutions)
        ShadowBinder.setCallingUid(2000)
        repeat(2) {
            assertEquals(0L, provider.call("generation", null, null).getLong("generation", -1))
        }
        assertEquals(1, resolutions)
    }
}
