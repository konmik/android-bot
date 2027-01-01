package com.zoffl.android.bot.settings

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import com.zoffl.android.bot.R
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.settings.TelemetrySettingsStore
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class TelemetrySettingsStoreTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Test
    fun defaultsToEnabledAndPersistsChangesAcrossInstances() = runTest {
        val dispatchers = mockDispatchers(StandardTestDispatcher(testScheduler))
        val first = TelemetrySettingsStore(context, dispatchers)

        assertTrue(first.isEnabled().assertSuccess())

        first.setEnabled(false).assertSuccess()
        assertFalse(TelemetrySettingsStore(context, dispatchers).isEnabled().assertSuccess())

        first.setEnabled(true).assertSuccess()
        assertTrue(TelemetrySettingsStore(context, dispatchers).isEnabled().assertSuccess())
    }

    @Test
    fun returnsFailureWhenPreferencesCannotBeReadOrCommitted() = runTest {
        val dispatchers = mockDispatchers(StandardTestDispatcher(testScheduler))
        val editor = mockk<SharedPreferences.Editor>(relaxed = true) {
            every { putBoolean("enabled", false) } returns this
            every { commit() } returns false
        }
        val prefs = mockk<SharedPreferences> {
            every { getBoolean("enabled", true) } throws IllegalStateException("read broken")
            every { edit() } returns editor
        }
        val failingContext = mockk<Context> {
            every { getString(R.string.telemetry_error_load) } returns "Could not load analytics and crash reporting settings."
            every { getString(R.string.telemetry_error_save) } returns "Could not save analytics and crash reporting settings."
            every { getSharedPreferences("telemetry", Context.MODE_PRIVATE) } returns prefs
        }

        val store = TelemetrySettingsStore(failingContext, dispatchers)
        assertEquals("Could not load analytics and crash reporting settings.", store.isEnabled().assertFailure())
        assertEquals("Could not save analytics and crash reporting settings.", store.setEnabled(false).assertFailure())

        every { prefs.edit() } throws IllegalStateException("disk error")
        assertEquals("Could not save analytics and crash reporting settings.", store.setEnabled(false).assertFailure())
    }
}
