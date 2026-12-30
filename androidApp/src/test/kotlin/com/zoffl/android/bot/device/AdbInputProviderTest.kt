package com.zoffl.android.bot.device

import android.app.Application
import com.zoffl.android.bot.AdbInputProvider
import com.zoffl.android.bot.fixtures.mockAdbConnection
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.device.AdbInputGateway
import com.zoffl.android.bot.gateway.device.AdbInputRecoveryStore
import com.zoffl.android.bot.stateful.device.AdbInputSession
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
    fun generationReadsDoNotWaitForTheMainThread() {
        val dispatchers = mockDispatchers(Dispatchers.Unconfined)
        val gateway = AdbInputGateway(dispatchers)
        val store = AdbInputRecoveryStore(RuntimeEnvironment.getApplication(), dispatchers)
        val session = AdbInputSession(mockAdbConnection(), gateway, store, dispatchers)
        val provider = AdbInputProvider(session, dispatchers)
        assertTrue(provider.onCreate())
        ShadowBinder.setCallingUid(2000)
        repeat(2) {
            assertEquals(0L, provider.call("generation", null, null).getLong("generation", -1))
        }
    }
}
