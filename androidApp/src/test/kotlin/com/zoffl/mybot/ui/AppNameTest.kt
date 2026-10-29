package com.zoffl.mybot.ui

import android.app.Application
import com.zoffl.mybot.BuildConfig
import com.zoffl.mybot.R
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class AppNameTest {
    @Test
    fun launcherAndNotificationsUseTheConfiguredName() {
        val app = RuntimeEnvironment.getApplication()
        assertEquals(BuildConfig.APP_NAME, app.applicationInfo.loadLabel(app.packageManager).toString())
        assertEquals("${BuildConfig.APP_NAME} session", app.getString(R.string.session_channel_name, BuildConfig.APP_NAME))
        assertEquals("Starting ${BuildConfig.APP_NAME}", app.getString(R.string.session_starting, BuildConfig.APP_NAME))
        assertEquals("${BuildConfig.APP_NAME} is running. Tap to return to chat.", app.getString(R.string.session_running, BuildConfig.APP_NAME))
        assertEquals("${BuildConfig.APP_NAME} is controlling your device.", app.getString(R.string.device_control_active, BuildConfig.APP_NAME))
    }
}
