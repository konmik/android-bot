package com.zoffl.android.bot

import android.R as AndroidR
import androidx.core.splashscreen.R as SplashR
import android.app.Application
import android.content.res.Configuration
import android.view.ContextThemeWrapper
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34, 37])
class SplashThemeTest {
    @Test
    fun splashAndAppBackgroundsUseTheSameSystemColorInBothThemes() {
        val app = RuntimeEnvironment.getApplication()
        for ((mode, systemColor) in listOf(Configuration.UI_MODE_NIGHT_NO to AndroidR.color.system_background_light,
            Configuration.UI_MODE_NIGHT_YES to AndroidR.color.system_background_dark)) {
            val configuration = Configuration(app.resources.configuration).apply {
                uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or mode
            }
            val context = app.createConfigurationContext(configuration)
            val expected = context.getColor(systemColor)
            assertEquals(expected, context.getColor(R.color.app_background))
            val launch = ContextThemeWrapper(context, R.style.AppStartingTheme)
            launch.obtainStyledAttributes(intArrayOf(AndroidR.attr.windowSplashScreenBackground,
                SplashR.attr.postSplashScreenTheme)).use {
                assertEquals(expected, it.getColor(0, -1))
                assertEquals(R.style.AppTheme, it.getResourceId(1, 0))
            }
            ContextThemeWrapper(context, R.style.AppTheme)
                .obtainStyledAttributes(intArrayOf(AndroidR.attr.windowBackground)).use {
                    assertEquals(expected, it.getColor(0, -1))
                }
        }
    }
}
