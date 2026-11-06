package com.zoffl.mybot

import com.zoffl.mybot.util.assertSuccess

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
import com.zoffl.mybot.ui.adb.AdbPairingService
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
    private val disconnected = object : ExternalResource() {
        override fun before() {
            app.stopService(Intent(app, AdbPairingService::class.java))
            app.getSharedPreferences("adb", Context.MODE_PRIVATE).edit().putBoolean("enabled", false).commit()
            testAdbSetup().start(helperCoverage.context)
            runBlocking { helperCoverage.disconnect().assertSuccess() }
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
    val rules: RuleChain = RuleChain.outerRule(helperCoverage).around(disconnected).around(compose)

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
        assertFalse(testAdbConnection().state.value.connected)
    }

    @Test
    fun startingPairingAgainReopensDeveloperOptions() {
        compose.onNodeWithText("Start pairing").performClick()
        compose.waitUntil(5_000) { pairingNotification() != null }
        val instruction = "Open Wireless debugging and choose Pair device with pairing code."
        assertEquals(instruction, checkNotNull(pairingNotification()).extras.getCharSequence(Notification.EXTRA_TEXT).toString())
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
        compose.waitUntil(5_000) { pairingNotification() != null }
        val pair = checkNotNull(pairingNotification()).actions.first { it.title.toString() == "Enter pairing code" }
        reply(pair, "000000")
        compose.waitUntil(35_000) {
            val message = testAdbPairingState().state.value.message
            val notification = pairingNotification()
            message.startsWith("Pairing timed out.") &&
                notification?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString() == message &&
                notification.actions.any { it.title.toString() == "Enter pairing code" }
        }
        val message = testAdbPairingState().state.value.message
        val notification = checkNotNull(pairingNotification())
        assertEquals(message, notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals(listOf("Enter pairing code", "Cancel"), notification.actions.map { it.title.toString() })
        compose.onNodeWithText(message).performScrollTo().assertIsDisplayed()
        assertFalse(testAdbConnection().state.value.connected)
        val retry = notification.actions.first { it.title.toString() == "Enter pairing code" }
        reply(retry, "12345")
        compose.waitUntil(5_000) { testAdbPairingState().state.value.message == "Enter the six-digit pairing code." }
    }

    @Test
    fun restartingDuringPairingCancelsTheOldAttemptAndRestoresPairAction() {
        compose.onNodeWithText("Start pairing").performClick()
        compose.waitUntil(5_000) { pairingNotification() != null }
        val pair = checkNotNull(pairingNotification()).actions.first { it.title.toString() == "Enter pairing code" }
        reply(pair, "000000")
        compose.waitUntil(5_000) { testAdbPairingState().state.value.message == "Pairing with this phone..." }
        val cancel = checkNotNull(pairingNotification()).actions.first { it.title.toString() == "Cancel" }
        compose.onNodeWithText("Start pairing").performClick()
        compose.waitUntil(5_000) {
            testAdbPairingState().state.value.message == "Open Wireless debugging and choose Pair device with pairing code." &&
                pairingNotification()?.actions?.any { it.title.toString() == "Enter pairing code" } == true
        }
        reply(pair, "000000")
        cancel.actionIntent.send()
        instrumentation.waitForIdleSync()
        assertTrue(pairingNotification() != null)
        assertEquals("Open Wireless debugging and choose Pair device with pairing code.", testAdbPairingState().state.value.message)
        Intents.intended(hasAction(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS), Intents.times(2))
    }

    @Test
    fun anExistingConnectionFinishesSetupWhileWaitingForACode() {
        val port = InstrumentationRegistry.getArguments().getString("adbPort", "5555").toInt()
        compose.onNodeWithText("Start pairing").performClick()
        compose.waitUntil(5_000) { pairingNotification() != null }
        runBlocking { helperCoverage.connect(port, instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)) }
        compose.waitUntil(5_000) { pairingNotification() == null }
        assertTrue(testAdbConnection().state.value.connected)
        assertEquals("Connected. Device control is ready.", testAdbPairingState().state.value.message)
    }

    @Test
    fun invalidNotificationRepliesAllowRetryAndOldActionsAreIgnored() {
        compose.onNodeWithText("Start pairing").performClick()
        compose.waitUntil(5_000) { pairingNotification() != null }
        for (code in listOf("", "12345", "1234567", "12345a", " 123456", "123456 ")) {
            val notification = checkNotNull(pairingNotification())
            val pair = notification.actions.first { it.title.toString() == "Enter pairing code" }
            val cancel = notification.actions.first { it.title.toString() == "Cancel" }
            reply(pair, code)
            compose.waitUntil(5_000) {
                pairingNotification()?.actions?.firstOrNull { it.title.toString() == "Enter pairing code" }?.actionIntent != pair.actionIntent
            }
            instrumentation.waitForIdleSync()
            val current = checkNotNull(pairingNotification()).actions.first { it.title.toString() == "Enter pairing code" }
            assertFalse(pair.actionIntent == current.actionIntent)
            reply(pair, "123456")
            cancel.actionIntent.send()
            instrumentation.waitForIdleSync()
            assertEquals("Enter the six-digit pairing code.", testAdbPairingState().state.value.message)
            assertTrue(pairingNotification() != null)
            assertFalse(testAdbConnection().state.value.connected)
        }
        checkNotNull(pairingNotification()).actions.first { it.title.toString() == "Cancel" }.actionIntent.send()
        compose.waitUntil(5_000) { pairingNotification() == null }
        assertFalse(testAdbSetup().state.value.enabled)
        assertFalse(testAdbConnection().state.value.connected)
    }

    @Test
    fun pairingCanBeCancelledWhileWaitingForConnection() {
        compose.onNodeWithText("Start pairing").performClick()
        compose.waitUntil(5_000) { pairingNotification() != null }
        val oldPair = checkNotNull(pairingNotification()).actions.first { it.title.toString() == "Enter pairing code" }
        testAdbConnection().initialize(helperCoverage.context)
        testAdbSetup().enableAutoConnect().assertSuccess()
        compose.onNodeWithText("Disconnect").assertDoesNotExist()
        checkNotNull(pairingNotification()).actions.first { it.title.toString() == "Cancel" }.actionIntent.send()
        compose.waitUntil(5_000) { pairingNotification() == null && !testAdbSetup().state.value.enabled }
        reply(oldPair, "123456")
        instrumentation.waitForIdleSync()
        compose.waitUntil(5_000) { pairingNotification() == null }
        assertFalse(testAdbConnection().state.value.connected)
        assertFalse(app.getSharedPreferences("adb", Context.MODE_PRIVATE).getBoolean("enabled", true))
    }

    @Test
    fun backReturnsToMainWithoutConnecting() {
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Set up device control").assertIsDisplayed()
        compose.onNodeWithText("Start pairing").assertDoesNotExist()
        assertFalse(testAdbConnection().state.value.connected)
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
