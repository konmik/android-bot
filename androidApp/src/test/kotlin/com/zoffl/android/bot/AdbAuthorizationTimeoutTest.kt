package com.zoffl.android.bot

import android.app.Application
import android.os.Looper
import android.provider.Settings
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.device.AdbAuthorizationTimeoutSetting
import com.zoffl.android.bot.gateway.device.isAdbAuthorizationTimeoutDisabled
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.device.AdbAuthorizationTimeout
import com.zoffl.android.bot.util.Result
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class, sdk = [37])
@OptIn(ExperimentalCoroutinesApi::class)
class AdbAuthorizationTimeoutTest {
    @Test
    fun onlyAnExplicitZeroDisablesAuthorizationTimeout() {
        for (value in listOf(null, "", "604800000", "-1", "false", "0.0", "9223372036854775808")) {
            assertFalse(value, isAdbAuthorizationTimeoutDisabled(value))
        }
        for (value in listOf("0", " 0 ", "000")) {
            assertTrue(value, isAdbAuthorizationTimeoutDisabled(value))
        }
    }

    @Test
    fun observationReadsTheSettingAndReleasesItsObserverWhenStopped() = runTest {
        val app = RuntimeEnvironment.getApplication()
        val resolver = app.contentResolver
        val uri = Settings.Global.getUriFor(AdbAuthorizationTimeoutSetting.SETTING)
        Settings.Global.putString(resolver, AdbAuthorizationTimeoutSetting.SETTING, "0")
        val dispatcher = StandardTestDispatcher(testScheduler)
        val setting = AdbAuthorizationTimeoutSetting(app, mockDispatchers(dispatcher))
        val timeout = AdbAuthorizationTimeout(setting, mockDispatchers(dispatcher))
        assertFalse(timeout.state.value.disabled)
        timeout.startObserving()
        timeout.startObserving()
        runCurrent()
        assertTrue(timeout.state.value.disabled)
        assertEquals(1, shadowOf(resolver).getContentObservers(uri).size)
        Settings.Global.putString(resolver, AdbAuthorizationTimeoutSetting.SETTING, "604800000")
        shadowOf(Looper.getMainLooper()).idle()
        runCurrent()
        assertFalse(timeout.state.value.disabled)
        Settings.Global.putString(resolver, AdbAuthorizationTimeoutSetting.SETTING, "0")
        shadowOf(Looper.getMainLooper()).idle()
        runCurrent()
        assertTrue(timeout.state.value.disabled)
        Settings.Global.putString(resolver, AdbAuthorizationTimeoutSetting.SETTING, null)
        assertFalse(timeout.refresh().assertSuccess())
        assertFalse(timeout.state.value.disabled)
    }

    @Test
    fun staleRefreshReturnCannotOverwriteNewerObservedReading() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val changes = MutableSharedFlow<Boolean>(extraBufferCapacity = 4)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val setting = mockk<AdbAuthorizationTimeoutSetting> {
            every { this@mockk.changes } returns changes
            every { startObserving() } just runs
            coEvery { isDisabled() } coAnswers {
                started.complete(Unit)
                release.await()
                Result.Success(false)
            }
        }
        val timeout = AdbAuthorizationTimeout(setting, mockDispatchers(dispatcher))
        val refreshJob = launch { timeout.refresh().assertSuccess() }
        started.await()
        changes.tryEmit(true)
        runCurrent()
        assertTrue(timeout.state.value.disabled)

        release.complete(Unit)
        refreshJob.join()
        runCurrent()
        assertTrue(timeout.state.value.disabled)
    }
}
