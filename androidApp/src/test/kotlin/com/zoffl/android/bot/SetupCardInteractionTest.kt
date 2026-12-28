package com.zoffl.android.bot

import android.app.Application
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.junit.rules.RuleChain
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.zoffl.android.bot.ui.main.DeviceControlAccessCard
import com.zoffl.android.bot.ui.main.ModelSetupCard
import com.zoffl.android.bot.ui.main.ScreenCredentialCard
import com.zoffl.android.bot.ui.main.SearchSetupCard
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h915dp-xxhdpi")
class SetupCardInteractionTest {
    private val compose = createComposeRule()
    @get:Rule val robolectricRules: RuleChain = robolectricComposeRules(compose)

    @Test
    fun modelSetupIsAvailableByDefaultAndDisabledWhileSetupCannotStart() {
        var enabled by mutableStateOf(true)
        var clicks = 0
        compose.setContent {
            MaterialTheme {
                if (enabled) ModelSetupCard(onSetUp = { clicks++ })
                else ModelSetupCard(onSetUp = { clicks++ }, modifier = Modifier.testTag("model-card"), enabled = false)
            }
        }
        compose.onNodeWithText("Set up model").performClick()
        assertEquals(1, clicks)
        compose.runOnIdle { enabled = false }
        compose.onNodeWithTag("model-card").assertIsDisplayed()
        compose.onNodeWithText("Set up model").assertIsNotEnabled().performClick()
        assertEquals(1, clicks)
    }

    @Test
    fun deviceSetupActionOpensItsSetup() {
        var clicks = 0
        compose.setContent { MaterialTheme { DeviceControlAccessCard(onSetUp = { clicks++ }) } }
        compose.onNodeWithText("Set up device control").performClick()
        assertEquals(1, clicks)
    }

    @Test
    fun screenCredentialActionOpensItsSettings() {
        var clicks = 0
        compose.setContent { MaterialTheme { ScreenCredentialCard(onSettings = { clicks++ }) } }
        compose.onNode(hasText("Set up screen unlock") and hasClickAction()).performClick()
        assertEquals(1, clicks)
    }

    @Test
    fun searchSetupActionOpensItsSettings() {
        var clicks = 0
        compose.setContent { MaterialTheme { SearchSetupCard(onSettings = { clicks++ }) } }
        compose.onNode(hasText("Set up web search") and hasClickAction()).performClick()
        assertEquals(1, clicks)
    }
}
