package com.zoffl.android.bot.gateway.analytics

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class SetupAnalyticsStoreTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        context.getSharedPreferences("app_analytics", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun readsFalseInitiallyAndPersistsTrueAcrossInstances() = runTest {
        val store = SetupAnalyticsStore(context, mockDispatchers())

        assertFalse(store.isSetupCompletedLogged().assertSuccess())
        store.markSetupCompletedLogged().assertSuccess()
        assertTrue(store.isSetupCompletedLogged().assertSuccess())
        assertTrue(SetupAnalyticsStore(context, mockDispatchers()).isSetupCompletedLogged().assertSuccess())
    }

    @Test
    fun returnsFailureWhenPreferencesOpenOrReadFails() = runTest {
        val openFailureContext = spyk(context) {
            every { getSharedPreferences("app_analytics", Context.MODE_PRIVATE) } throws SecurityException("Denied")
        }
        assertEquals(
            "Could not read setup analytics state.",
            SetupAnalyticsStore(openFailureContext, mockDispatchers()).isSetupCompletedLogged().assertFailure(),
        )

        val readFailurePrefs = mockk<SharedPreferences> {
            every { getBoolean("setup_completed_logged", false) } throws ClassCastException("Corrupt")
        }
        val readFailureContext = spyk(context) {
            every { getSharedPreferences("app_analytics", Context.MODE_PRIVATE) } returns readFailurePrefs
        }
        assertEquals(
            "Could not read setup analytics state.",
            SetupAnalyticsStore(readFailureContext, mockDispatchers()).isSetupCompletedLogged().assertFailure(),
        )
    }

    @Test
    fun returnsFailureWhenPreferencesOpenOrCommitFails() = runTest {
        val openFailureContext = spyk(context) {
            every { getSharedPreferences("app_analytics", Context.MODE_PRIVATE) } throws SecurityException("Denied")
        }
        assertEquals(
            "Could not persist setup analytics state.",
            SetupAnalyticsStore(openFailureContext, mockDispatchers()).markSetupCompletedLogged().assertFailure(),
        )

        val editor = mockk<SharedPreferences.Editor>()
        every { editor.putBoolean("setup_completed_logged", true) } returns editor
        every { editor.commit() } returns false
        val commitFailurePrefs = mockk<SharedPreferences> {
            every { edit() } returns editor
        }
        val commitFailureContext = spyk(context) {
            every { getSharedPreferences("app_analytics", Context.MODE_PRIVATE) } returns commitFailurePrefs
        }
        assertEquals(
            "Could not persist setup analytics state.",
            SetupAnalyticsStore(commitFailureContext, mockDispatchers()).markSetupCompletedLogged().assertFailure(),
        )

        every { editor.commit() } throws IllegalStateException("Disk error")
        assertEquals(
            "Disk error",
            SetupAnalyticsStore(commitFailureContext, mockDispatchers()).markSetupCompletedLogged().assertFailure(),
        )
    }
}
