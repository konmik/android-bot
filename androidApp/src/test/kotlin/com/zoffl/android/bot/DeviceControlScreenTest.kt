package com.zoffl.android.bot

import android.app.Application
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.junit.rules.RuleChain
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.zoffl.android.bot.fixtures.mockDeviceControl
import com.zoffl.android.bot.stateful.device.DeviceControlState
import com.zoffl.android.bot.stateful.device.DeviceState
import com.zoffl.android.bot.stateful.device.VirtualScreenSettings
import com.zoffl.android.bot.stateful.device.VirtualScreenSettingsState
import com.zoffl.android.bot.stateful.readiness.Readiness
import androidx.compose.material3.MaterialTheme
import com.zoffl.android.bot.ui.settings.devicecontrol.DeviceControlScreen
import com.zoffl.android.bot.ui.settings.devicecontrol.DeviceControlViewModel
import com.zoffl.android.bot.util.Result
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h915dp-xxhdpi")
class DeviceControlScreenTest {
    private val compose = createComposeRule()
    @get:Rule val robolectricRules: RuleChain = robolectricComposeRules(compose)

    @Test
    fun togglesKeepVirtualScreenAlwaysOnSetting() {
        val deviceState = MutableStateFlow<DeviceState>(Readiness.Ready(DeviceControlState(connected = true)))
        val settingsState = MutableStateFlow<VirtualScreenSettingsState>(VirtualScreenSettingsState.Loaded(alwaysOn = false))
        val settings = mockk<VirtualScreenSettings> {
            every { state } returns settingsState
            coEvery { ensureLoaded() } returns Result.Success(Unit)
            coEvery { setAlwaysOn(any()) } answers {
                settingsState.value = VirtualScreenSettingsState.Loaded(alwaysOn = firstArg())
                Result.Success(Unit)
            }
        }
        val model = DeviceControlViewModel(mockDeviceControl(deviceState), settings)

        compose.setContent {
            MaterialTheme {
                DeviceControlScreen(onOpen = {}, model = model)
            }
        }

        val toggle = compose.onNodeWithText("Keep virtual screen always on")
        toggle.assertIsDisplayed()
        toggle.assertIsOff()

        toggle.performClick()
        compose.waitForIdle()
        toggle.assertIsOn()

        toggle.performClick()
        compose.waitForIdle()
        toggle.assertIsOff()
    }
}
