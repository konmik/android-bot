package com.zoffl.android.bot

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.android.bot.TestApp as App
import com.zoffl.android.bot.gateway.settings.BackupConnection
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.util.Result
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

class SettingsTelemetryTest {
    @get:Rule
    val compose = createComposeRule()

    private val context: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext

    @Before
    fun clearTelemetryPreferences() {
        context.getSharedPreferences("telemetry", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After
    fun restoreTelemetryPreferences() {
        context.getSharedPreferences("telemetry", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun analyticsAndCrashReportsTogglePersistsAcrossSettingsVisits() {
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(chat = ChatState.Ready())),
                onSend = {},
                loadBackup = { Result.Success(BackupConnection()) },
            )
        }

        compose.openSettings()
        val toggle = compose.onNodeWithText("Analytics and crash reports")
        toggle.performScrollTo().assertIsDisplayed().assertIsOn().assertIsEnabled()

        toggle.performClick()
        toggle.assertIsOff()
        compose.runOnIdle {
            assertFalse(context.getSharedPreferences("telemetry", Context.MODE_PRIVATE).getBoolean("enabled", true))
        }

        compose.onNodeWithContentDescription("Back").performClick()
        compose.openSettings()
        toggle.performScrollTo().assertIsDisplayed().assertIsOff().assertIsEnabled()

        toggle.performClick()
        toggle.assertIsOn()
        compose.runOnIdle {
            assertTrue(context.getSharedPreferences("telemetry", Context.MODE_PRIVATE).getBoolean("enabled", false))
        }
    }
}
