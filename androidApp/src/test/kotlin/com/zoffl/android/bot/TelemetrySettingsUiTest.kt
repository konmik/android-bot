package com.zoffl.android.bot

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.zoffl.android.bot.fixtures.fixtureHome
import com.zoffl.android.bot.gateway.settings.BackupConnection
import com.zoffl.android.bot.stateful.device.DeviceState
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.stateful.settings.BackupSettings
import com.zoffl.android.bot.stateful.settings.BackupSettingsState
import com.zoffl.android.bot.stateful.settings.ProviderModelsClient
import com.zoffl.android.bot.stateful.settings.TelemetrySettings
import com.zoffl.android.bot.stateful.settings.TelemetrySettingsState
import com.zoffl.android.bot.ui.settings.home.SettingsHomeScreen
import com.zoffl.android.bot.util.Result
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h915dp-xxhdpi")
class TelemetrySettingsUiTest {
    private val compose = createComposeRule()
    @get:Rule val robolectricRules: RuleChain = robolectricComposeRules(compose)

    private fun loadedBackupSettings(): BackupSettings = mockk {
        every { state } returns MutableStateFlow<BackupSettingsState>(BackupSettingsState.Loaded(BackupConnection()))
        coEvery { load() } returns Result.Success(BackupConnection())
    }

    private fun idleProviders(): ProviderModelsClient = mockk {
        every { state } returns MutableStateFlow(Readiness.NotSetUp)
    }

    @Test
    fun switchReflectsLoadingFailedSavingLoadedAndErrorStates() {
        val telemetryState = MutableStateFlow<TelemetrySettingsState>(TelemetrySettingsState.Unloaded)
        var saveCalls = 0
        val telemetry = mockk<TelemetrySettings> {
            every { state } returns telemetryState
            coEvery { load() } returns Result.Success(Unit)
            coEvery { setEnabled(any()) } coAnswers {
                saveCalls += 1
                val desired = firstArg<Boolean>()
                telemetryState.value = TelemetrySettingsState.Loaded(enabled = desired)
                Result.Success(Unit)
            }
        }
        val model = fixtureHome(
            providers = idleProviders(),
            device = MutableStateFlow<DeviceState>(Readiness.NotSetUp),
            settings = loadedBackupSettings(),
            telemetry = telemetry,
        )

        compose.setContent {
            MaterialTheme {
                SettingsHomeScreen(onNavigate = {}, model = model)
            }
        }

        val toggle = compose.onNodeWithText("Analytics and crash reports")
        toggle.performScrollTo().assertIsDisplayed().assertIsOff().assertIsNotEnabled()

        compose.runOnIdle { telemetryState.value = TelemetrySettingsState.Failed("Could not load analytics and crash reporting settings.") }
        toggle.assertIsOff().assertIsNotEnabled()
        compose.onNodeWithText("Could not load analytics and crash reporting settings.").performScrollTo().assertIsDisplayed()

        compose.runOnIdle { telemetryState.value = TelemetrySettingsState.Loaded(enabled = true, saving = true) }
        toggle.assertIsOn().assertIsNotEnabled()

        compose.runOnIdle {
            telemetryState.value = TelemetrySettingsState.Loaded(
                enabled = true,
                saving = false,
                error = "Could not save analytics and crash reporting settings.",
            )
        }
        compose.onNodeWithText("Could not save analytics and crash reporting settings.").performScrollTo().assertIsDisplayed()
        toggle.assertIsOn().assertIsEnabled()

        toggle.performClick()
        toggle.assertIsOff().assertIsEnabled()
        compose.onNodeWithText("Could not save analytics and crash reporting settings.").assertDoesNotExist()
        compose.runOnIdle { assertEquals(1, saveCalls) }
    }
}
