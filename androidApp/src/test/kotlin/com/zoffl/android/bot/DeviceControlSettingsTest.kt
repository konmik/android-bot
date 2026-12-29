package com.zoffl.android.bot

import android.app.Application
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import android.app.Activity
import android.app.Instrumentation
import android.provider.Settings
import com.zoffl.android.bot.fixtures.fixtureAdb
import com.zoffl.android.bot.fixtures.mockPermissions
import com.zoffl.android.bot.gateway.device.AdbPairingLauncher
import com.zoffl.android.bot.gateway.permissions.AppPermission
import com.zoffl.android.bot.gateway.permissions.AppPermissionState
import io.mockk.every
import io.mockk.mockk

import com.zoffl.android.bot.stateful.device.AdbSetupState
import com.zoffl.android.bot.stateful.device.DeviceControlState
import com.zoffl.android.bot.stateful.readiness.Readiness

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.espresso.intent.Intents
import androidx.test.espresso.intent.matcher.IntentMatchers.hasAction
import androidx.test.espresso.intent.matcher.IntentMatchers.hasExtra
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.android.bot.stateful.chat.ChatConversationData
import com.zoffl.android.bot.stateful.chat.ChatState
import com.zoffl.android.bot.stateful.chat.withData
import com.zoffl.android.bot.stateful.projects.Project
import com.zoffl.android.bot.stateful.projects.ProjectsState
import com.zoffl.android.bot.TestApp as App
import kotlinx.coroutines.flow.MutableStateFlow
import com.zoffl.android.bot.stateful.device.PairingStatus
import com.zoffl.android.bot.ui.settings.adbsetup.AdbSetupScreen
import com.zoffl.android.bot.stateful.device.AdbSetupStatusKind
import org.hamcrest.Matchers.allOf
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import com.zoffl.android.bot.stateful.chat.data

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h915dp-xxhdpi")
class DeviceControlSettingsTest {
    private val compose = createComposeRule()
    @get:Rule val robolectricRules: RuleChain = robolectricComposeRules(compose)

    @Test
    fun notificationPermissionBlockerIsVisibleAndOpensNotificationSettings() {
        val service = TestComponents()
        val permissionsState = MutableStateFlow(AppPermissionState(listOf(AppPermission.Notifications)))
        var pairingStarts = 0
        val launcher = mockk<AdbPairingLauncher> { every { start() } answers { pairingStarts++ } }
        val model = fixtureAdb(
            service.device,
            MutableStateFlow(AdbSetupState()),
            MutableStateFlow<PairingStatus>(PairingStatus.Ready()),
            permissions = mockPermissions(permissionsState),
            pairingLauncher = launcher,
        )
        val packageName = InstrumentationRegistry.getInstrumentation().targetContext.packageName
        val notificationSettings = allOf(hasAction(Settings.ACTION_APP_NOTIFICATION_SETTINGS), hasExtra(Settings.EXTRA_APP_PACKAGE, packageName))
        Intents.init()
        try {
            Intents.intending(notificationSettings).respondWith(Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null))
            compose.setContent { MaterialTheme { AdbSetupScreen(onDone = {}, model = model) } }
            compose.onNodeWithText("Start pairing").performClick()
            compose.onNodeWithText("Allow notifications to enter the pairing code while Android Settings is open.").assertIsDisplayed()
            compose.runOnIdle { assertEquals(0, pairingStarts) }
            compose.onNodeWithText("Open notification settings").assertIsDisplayed().performClick()
            Intents.intended(notificationSettings)
            compose.runOnIdle { permissionsState.value = AppPermissionState(emptyList()) }
            compose.onNodeWithText("Start pairing").performClick()
            compose.onNodeWithText("Open notification settings").assertDoesNotExist()
            compose.runOnIdle { assertEquals(1, pairingStarts) }
        } finally {
            Intents.release()
        }
    }

    @Test
    fun pairingProgressBecomesAnActionableError() {
        val pairing = MutableStateFlow<PairingStatus>(PairingStatus.Pairing("token", R.string.adb_pairing_status_pairing, showOnScreen = true, kind = AdbSetupStatusKind.Progress))
        val model = fixtureAdb(TestComponents().device, MutableStateFlow(AdbSetupState(enabled = true)), pairing)
        compose.setContent {
            MaterialTheme {
                AdbSetupScreen(onDone = {}, model = model)
            }
        }
        compose.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertIsDisplayed()
        compose.onNodeWithText(InstrumentationRegistry.getInstrumentation().targetContext.getString(R.string.adb_pairing_status_pairing)).assertDoesNotExist()
        compose.runOnIdle {
            pairing.value = PairingStatus.Waiting("token", R.string.adb_pairing_status_enter_code, showOnScreen = true, kind = AdbSetupStatusKind.Error)
        }
        compose.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertDoesNotExist()
        compose.onNodeWithText("Enter the six-digit pairing code.").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Start pairing").assertIsDisplayed().assertIsEnabled()
    }

    @Test
    fun setupOnlyOffersPairingWhileNotConnected() {
        val service = TestComponents()
        val enabled = MutableStateFlow(AdbSetupState())
        var pairingStarted = 0
        val launcher = mockk<AdbPairingLauncher> { every { start() } answers { pairingStarted++ } }
        val model = fixtureAdb(
            service.device,
            enabled,
            MutableStateFlow<PairingStatus>(PairingStatus.Ready()),
            pairingLauncher = launcher,
        )
        compose.setContent {
            MaterialTheme {
                AdbSetupScreen(onDone = {}, model = model)
            }
        }
        compose.onNodeWithText("Start pairing").assertIsDisplayed().assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(1, pairingStarted) }
        compose.onNodeWithText("Disconnect").assertDoesNotExist()
        compose.runOnIdle { enabled.value = AdbSetupState(enabled = true) }
        compose.onNodeWithText("Start pairing").assertIsDisplayed().assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(2, pairingStarted) }
        compose.onNodeWithText("Disconnect").assertDoesNotExist()
        compose.runOnIdle { service.update { it.copy(device = fixtureDevice(true)) } }
        compose.onNodeWithText("Start pairing").assertDoesNotExist()
        compose.onNodeWithText("Disconnect").assertDoesNotExist()
        compose.runOnIdle { service.update { it.copy(device = fixtureDevice(false)) }; enabled.value = AdbSetupState() }
        compose.onNodeWithText("Start pairing").assertIsDisplayed().assertIsEnabled()
    }

    @Test
    fun mainScreenOffersDeviceControlSetupWithoutShowingItInChat() {
        val device = mutableStateOf(fixtureDevice(false))
        val state = mutableStateOf<ChatState>(ChatState.Ready())
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(searchSettings = fixtureSearch("fixture"), chat = state.value, providers = fixtureProvider(authenticatedModelCatalog()), credentialStatus = storedScreenCredential(), projects = ProjectsState(listOf(Project("My bot", "bot"))), device = device.value)),
                onSend = {},
            )
        }
        val card = compose.onNodeWithText("Let bots control your phone")
        card.assertIsDisplayed()
        compose.onNodeWithText("Open chat").assertDoesNotExist()
        compose.onNodeWithText("My bot").assertDoesNotExist()
        compose.onNodeWithContentDescription("New project").assertDoesNotExist()
        compose.onNodeWithText("Pair with Android debugging to let bots tap, type, and open apps for you.").assertIsDisplayed()
        compose.onNodeWithText("Device control stays on this phone.").assertIsDisplayed()
        compose.onNodeWithText("Set up device control").performClick()
        compose.onNodeWithText("Start pairing").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.runOnIdle {
            state.value = state.value.withData(state.value.data.copy(requiresDeviceControlAccess = true))
            device.value = fixtureDevice(true)
        }
        card.assertDoesNotExist()
        compose.onNodeWithText("Open chat").assertIsDisplayed()
        compose.onNodeWithText("My bot").assertIsDisplayed()
        compose.onNodeWithContentDescription("New project").assertIsDisplayed()
        compose.runOnIdle {
            state.value = ChatState.Ready(ChatConversationData(cwd = "/projects/another-chat"))
            device.value = fixtureDevice(false)
        }
        card.assertIsDisplayed()
        compose.onNodeWithText("Open chat").assertDoesNotExist()
        compose.onNodeWithText("My bot").assertDoesNotExist()
        compose.onNodeWithContentDescription("New project").assertDoesNotExist()
        compose.runOnIdle { device.value = fixtureDevice(true) }
        compose.onNodeWithText("Open chat").performClick()
        compose.runOnIdle { device.value = Readiness.Ready(DeviceControlState(connected = false)) }
        card.assertDoesNotExist()
        compose.onNodeWithText("Message").assertIsDisplayed()
        compose.runOnIdle {
            state.value = state.value.withData(state.value.data.copy(requiresDeviceControlAccess = true))
            device.value = fixtureDevice(false)
        }
        card.assertIsDisplayed()
        compose.onNodeWithText("Message").assertDoesNotExist()
    }

    @Test
    fun settingsShowsLiveConnectionStateAndOpensAndroidDebugging() {
        val connected = mutableStateOf(false)
        compose.setContent {
            App(
                components = rememberComponents(TestComponentState(searchSettings = fixtureSearch("fixture"), chat = ChatState.Ready(), device = fixtureDevice(connected.value))),
                onSend = {},
            )
        }
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.onNodeWithText("Disconnected").assertIsDisplayed()
        compose.onNodeWithText("Device control").performClick()
        compose.onNodeWithText("Disconnected").assertIsDisplayed()
        compose.onNodeWithText("Android debugging disconnected.").assertDoesNotExist()
        compose.onNodeWithText("Android debugging").performClick()
        compose.onNodeWithText("Start pairing").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.runOnIdle { connected.value = true }
        compose.onNodeWithText("Connected").assertIsDisplayed()
        compose.onNodeWithText("Android debugging connected.").assertDoesNotExist()
        compose.onNodeWithText("Android debugging").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Connected").assertIsDisplayed()
    }
}
