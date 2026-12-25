package com.zoffl.android.bot.ui

import android.app.Application
import com.zoffl.android.bot.BuildConfig
import com.zoffl.android.bot.R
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
        assertEquals("Working", app.getString(R.string.session_working))
        assertEquals("Idle", app.getString(R.string.session_idle))
    }
}
