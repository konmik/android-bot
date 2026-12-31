package com.zoffl.android.bot

import com.zoffl.android.bot.result.assertSuccess

import android.app.Activity
import android.app.UiAutomation
import android.app.Instrumentation.ActivityResult
import android.app.Notification
import android.app.NotificationManager
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.espresso.intent.Intents
import androidx.test.espresso.intent.matcher.IntentMatchers.hasAction
import androidx.test.espresso.intent.matcher.IntentMatchers.hasFlags
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.android.bot.stateful.device.AdbConnectionState
import kotlinx.coroutines.runBlocking
import org.hamcrest.Matchers.allOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.Before
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import androidx.test.filters.LargeTest
import com.zoffl.android.bot.stateful.device.messageRes

@LargeTest
class AdbSetupValidationTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext
    private val compose = AndroidComposeTestRule(
        ActivityScenarioRule(MainActivity::class.java),
    ) { rule ->
        var activity: MainActivity? = null
        rule.scenario.onActivity { activity = it }
        requireNotNull(activity)
    }
    private val notifications get() = app.getSystemService(NotificationManager::class.java)
    private val helperCoverage = HiddenHelperCoverageRule()
    private val timeout = AdbAuthorizationTimeoutRule()
    private val disconnected = object : ExternalResource() {
        override fun before() {
            app.stopService(Intent(app, AdbPairingService::class.java))
            app.getSharedPreferences("adb", Context.MODE_PRIVATE).edit().putBoolean("enabled", false).commit()
            runBlocking {
                testAdbSetup().start()
                helperCoverage.disconnect().assertSuccess()
            }
            instrumentation.uiAutomation.grantRuntimePermission(app.packageName, "android.permission.POST_NOTIFICATIONS")
            if (Build.VERSION.SDK_INT >= 37)
                instrumentation.uiAutomation.grantRuntimePermission(app.packageName, "android.permission.ACCESS_LOCAL_NETWORK")
            runBlocking {
                val port = InstrumentationRegistry.getArguments().getString("adbPort", "5555").toInt()
                helperCoverage.connect(port, instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)).assertSuccess()
                helperCoverage.disconnect().assertSuccess()
            }
            Intents.init()
            Intents.intending(hasAction(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
                .respondWith(ActivityResult(Activity.RESULT_OK, null))
        }

        override fun after() {
            app.stopService(Intent(app, AdbPairingService::class.java))
            runBlocking { helperCoverage.disconnect().assertSuccess() }
            Intents.release()
        }
    }

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(timeout).around(helperCoverage).around(disconnected).around(compose)

    @Before
    fun openSetup() {
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.onNodeWithText("Device control").performClick()
        compose.onNodeWithText("Android debugging").performClick()
        compose.onNodeWithContentDescription("Back").assertIsDisplayed()
    }

    @Test
    fun setupNeedsNoPortsOrCodeInTheActivity() {
        compose.onNodeWithText("Disconnected").assertIsDisplayed()
        compose.onNodeWithText("Pairing port").assertDoesNotExist()
        compose.onNodeWithText("Connection port").assertDoesNotExist()
        compose.onNodeWithText("Pairing code").assertDoesNotExist()
        compose.onNodeWithText("Start pairing").assertIsEnabled()
        compose.onNodeWithText("Disconnect").assertDoesNotExist()
        compose.activityRule.scenario.recreate()
        compose.onNodeWithText("Start pairing").assertIsEnabled()
        assertFalse(testAdbConnection().state.value is AdbConnectionState.Connected)
    }

    @Test
    fun startingPairingAgainReopensDeveloperOptions() {
        compose.onNodeWithText("Start pairing").performClick()
        val instruction = "Open Wireless debugging and choose Pair device with pairing code."
        assertEquals(instruction, awaitPairingNotification().extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        compose.onNodeWithText(instruction).assertDoesNotExist()
        compose.onNodeWithText("Start pairing").performClick()
        instrumentation.waitForIdleSync()
        Intents.intended(allOf(
            hasAction(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS),
            hasFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        ), Intents.times(2))
    }

    @Test
    fun unavailablePairingEndpointShowsAnErrorAndAllowsRetry() {
        compose.onNodeWithText("Start pairing").performClick()
        val pair = checkNotNull(awaitPairingNotification().pairingCodeAction())
        reply(pair, "000000")
        compose.waitUntil(35_000) {
            val message = pairingMessage()
            val notification = pairingNotification()
            message.startsWith("Pairing timed out.") &&
                notification?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString() == message &&
                notification.pairingCodeAction() != null
        }
        val message = pairingMessage()
        val notification = checkNotNull(pairingNotification())
        assertEquals(message, notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals(listOf("Enter pairing code", "Cancel"), notification.actions.map { it.title.toString() })
        compose.onNodeWithText(message).performScrollTo().assertIsDisplayed()
        assertFalse(testAdbConnection().state.value is AdbConnectionState.Connected)
        val retry = checkNotNull(notification.pairingCodeAction())
        reply(retry, "12345")
        compose.waitUntil(5_000) { pairingMessage() == "Enter the six-digit pairing code." }
    }

    @Test
    fun restartingDuringPairingCancelsTheOldAttemptAndRestoresPairAction() {
        compose.onNodeWithText("Start pairing").performClick()
        val pair = checkNotNull(awaitPairingNotification().pairingCodeAction())
        reply(pair, "000000")
        compose.waitUntil(5_000) {
            pairingNotification()?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString() ==
                app.getString(R.string.adb_pairing_status_pairing)
        }
        val cancel = checkNotNull(pairingNotification()).actions.first { it.title.toString() == "Cancel" }
        compose.onNodeWithText("Start pairing").performClick()
        compose.waitUntil(5_000) {
            pairingMessage() == "Open Wireless debugging and choose Pair device with pairing code." &&
                pairingNotification()?.pairingCodeAction()?.let { it.actionIntent != pair.actionIntent } == true
        }
        reply(pair, "000000")
        cancel.actionIntent.send()
        instrumentation.waitForIdleSync()
        assertTrue(pairingNotification() != null)
        assertEquals("Open Wireless debugging and choose Pair device with pairing code.", pairingMessage())
        Intents.intended(hasAction(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS), Intents.times(2))
    }

    @Test
    fun anExistingConnectionFinishesSetupWhileWaitingForACode() {
        val port = InstrumentationRegistry.getArguments().getString("adbPort", "5555").toInt()
        compose.onNodeWithText("Start pairing").performClick()
        awaitPairingNotification()
        runBlocking { helperCoverage.connect(port, instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)) }
        compose.waitUntil(5_000) { pairingNotification() == null }
        assertTrue(testAdbConnection().state.value is AdbConnectionState.Connected)
        assertEquals("Connected. Device control is ready.", pairingMessage())
    }

    @Test
    fun aConnectedDeviceWaitsForTheAuthorizationTimeoutSettingAndTracksLaterChanges() {
        timeout.set("604800000")
        compose.waitUntil(5_000) { !testAdbAuthorizationTimeout().state.value.disabled }
        compose.onNodeWithText("Disable authorization timeout").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Start pairing").performClick()
        awaitPairingNotification()
        val port = InstrumentationRegistry.getArguments().getString("adbPort", "5555").toInt()
        runBlocking { helperCoverage.connect(port, instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)).assertSuccess() }
        compose.onNodeWithText("Authorization timeout enabled").assertIsDisplayed()
        compose.onNodeWithText("Open Developer options").assertIsDisplayed().performClick()
        Intents.intended(hasAction(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS), Intents.times(2))
        compose.waitUntil(5_000) {
            pairingNotification()?.actions?.map { it.title.toString() } == listOf("Open Developer options", "Cancel")
        }
        assertTrue(testAdbConnection().state.value is AdbConnectionState.Connected)
        timeout.set("0")
        compose.waitUntil(5_000) { pairingNotification() == null }
        compose.onNodeWithText("Connected").assertIsDisplayed()
        compose.onNodeWithText("Open Developer options").assertDoesNotExist()
        assertEquals("Connected. Device control is ready.", pairingMessage())
        timeout.set("604800000")
        compose.waitUntil(5_000) { !testAdbAuthorizationTimeout().state.value.disabled }
        compose.onNodeWithText("Authorization timeout enabled").assertIsDisplayed()
        assertTrue(testAdbConnection().state.value is AdbConnectionState.Connected)
    }

    @Test
    fun invalidNotificationRepliesAllowRetryAndOldActionsAreIgnored() {
        compose.onNodeWithText("Start pairing").performClick()
        for (code in listOf("", "12345", "1234567", "12345a", " 123456", "123456 ")) {
            val notification = awaitPairingNotification()
            val pair = checkNotNull(notification.pairingCodeAction())
            val cancel = notification.actions.first { it.title.toString() == "Cancel" }
            SystemClock.sleep(250)
            reply(pair, code)
            compose.waitUntil(5_000) {
                pairingNotification()?.pairingCodeAction()?.let { it.actionIntent != pair.actionIntent } == true
            }
            instrumentation.waitForIdleSync()
            val current = checkNotNull(awaitPairingNotification().pairingCodeAction())
            assertFalse(pair.actionIntent == current.actionIntent)
            reply(pair, "123456")
            cancel.actionIntent.send()
            instrumentation.waitForIdleSync()
            assertEquals("Enter the six-digit pairing code.", pairingMessage())
            assertTrue(pairingNotification() != null)
            assertFalse(testAdbConnection().state.value is AdbConnectionState.Connected)
        }
        checkNotNull(pairingNotification()).actions.first { it.title.toString() == "Cancel" }.actionIntent.send()
        compose.waitUntil(5_000) { pairingNotification() == null }
        assertFalse(testAdbSetup().state.value.enabled)
        assertFalse(testAdbConnection().state.value is AdbConnectionState.Connected)
    }

    @Test
    fun cancellingPairingPreservesPreviouslyEnabledDeviceControl() {
        compose.onNodeWithText("Start pairing").performClick()
        val oldPair = checkNotNull(awaitPairingNotification().pairingCodeAction())
        runBlocking { testAdbSetup().enableAutoConnect().assertSuccess() }
        compose.onNodeWithText("Disconnect").assertDoesNotExist()
        checkNotNull(pairingNotification()).actions.first { it.title.toString() == "Cancel" }.actionIntent.send()
        compose.waitUntil(5_000) { pairingNotification() == null }
        reply(oldPair, "123456")
        instrumentation.waitForIdleSync()
        compose.waitUntil(5_000) { pairingNotification() == null }
        assertFalse(testAdbConnection().state.value is AdbConnectionState.Connected)
        assertTrue(testAdbSetup().state.value.enabled)
        assertTrue(app.getSharedPreferences("adb", Context.MODE_PRIVATE).getBoolean("enabled", false))
    }

    @Test
    fun backReturnsToMainWithoutConnecting() {
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Set up device control").assertIsDisplayed()
        compose.onNodeWithText("Start pairing").assertDoesNotExist()
        assertFalse(testAdbConnection().state.value is AdbConnectionState.Connected)
    }

    private fun pairingMessage(): String =
        testAdbPairing().state.value.messageRes?.let(app::getString).orEmpty()

    private fun awaitPairingNotification(): Notification {
        compose.waitUntil(5_000) { pairingNotification()?.pairingCodeAction() != null }
        return checkNotNull(pairingNotification())
    }

    private fun Notification.pairingCodeAction(): Notification.Action? = actions.orEmpty().firstOrNull { action ->
        action.remoteInputs.orEmpty().any { it.resultKey == AdbPairingService.CODE }
    }

    private fun pairingNotification(): Notification? = notifications.activeNotifications
        .firstOrNull { it.notification.channelId == "adb_pairing" }?.notification

    private fun reply(action: Notification.Action, code: String) {
        val intent = Intent()
        RemoteInput.addResultsToIntent(action.remoteInputs, intent, Bundle().apply {
            putCharSequence(AdbPairingService.CODE, code)
        })
        action.actionIntent.send(app, 0, intent)
    }
}
