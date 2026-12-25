package com.zoffl.android.bot

import android.app.KeyguardManager
import android.app.UiAutomation
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.view.Display
import androidx.test.filters.LargeTest
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.android.bot.gateway.device.ActionDisplay
import com.zoffl.android.bot.gateway.device.ControlStep
import com.zoffl.android.bot.gateway.device.DeviceResult
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.gateway.device.IntentLaunchSpec
import com.zoffl.android.bot.result.assertSuccess
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@LargeTest
class HiddenScreenLockIntegrationTest {
    @get:Rule(order = 0)
    val screenCredential = DisposableScreenCredentialRule()

    @get:Rule(order = 1)
    val helperCoverage = HiddenHelperCoverageRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext

    @Test
    fun hiddenActionsKeepTheMainScreenLockedUntilAVisibleLaunch() = runBlocking {
        val automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        if (Build.VERSION.SDK_INT >= 37) {
            automation.grantRuntimePermission(app.packageName, "android.permission.ACCESS_LOCAL_NETWORK")
        }
        val port = InstrumentationRegistry.getArguments().getString("adbPort", "5555").toInt()
        helperCoverage.connect(port, automation).assertSuccess()
        val deviceControl = testDeviceControl()
        val policy = DisplayPolicy.PhysicalAllowed
        val owner = deviceControl.register(policy)
        val keyguard = app.getSystemService(KeyguardManager::class.java)
        val displays = app.getSystemService(DisplayManager::class.java)
        val component = "${instrumentation.context.packageName}/com.zoffl.android.bot.HiddenLaunchActivity"
        try {
            ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand("input -d 0 keyevent 223"))
                .use { it.readBytes() }
            withTimeout(5000) {
                while (!keyguard.isDeviceLocked || !keyguard.isKeyguardLocked || displays.getDisplay(0).state != Display.STATE_OFF) delay(50)
            }
            UiAutomation::class.java.getMethod("destroy").invoke(automation)

            val launched = (deviceControl.executeStep(owner, ControlStep.LaunchIntent(IntentLaunchSpec(component = component)), ActionDisplay.Hidden, 45_000)
                .assertSuccess() as DeviceResult.Launched).result
            val hiddenDisplay = checkNotNull(launched.displayId)
            assertTrue("The app must launch on a hidden display", hiddenDisplay > 0)
            assertMainScreenLocked("hidden launch", keyguard, displays)

            val screenshot = (deviceControl.executeStep(owner, ControlStep.Screenshot, ActionDisplay.Hidden, 45_000)
                .assertSuccess() as DeviceResult.Captured).result
            assertEquals(hiddenDisplay, screenshot.displayId)
            assertMainScreenLocked("hidden screenshot", keyguard, displays)

            deviceControl.executeStep(owner, ControlStep.Tap(1f, 1f, screenshot.screenshotId, null), ActionDisplay.Hidden, 45_000).assertSuccess()
            assertMainScreenLocked("hidden tap", keyguard, displays)
            deviceControl.executeStep(owner, ControlStep.Press("back"), ActionDisplay.Hidden, 45_000).assertSuccess()
            assertMainScreenLocked("hidden back", keyguard, displays)

            deviceControl.executeStep(owner, ControlStep.LaunchIntent(IntentLaunchSpec(component = component)), ActionDisplay.Physical, 45_000).assertSuccess()
            assertFalse("A visible launch must unlock the device", keyguard.isDeviceLocked)
            assertFalse("A visible launch must dismiss the main keyguard", keyguard.isKeyguardLocked)
            assertEquals(Display.STATE_ON, displays.getDisplay(0).state)
        } finally {
            deviceControl.unregister(owner)
        }
    }

    private fun assertMainScreenLocked(action: String, keyguard: KeyguardManager, displays: DisplayManager) {
        assertTrue("$action must leave the device locked", keyguard.isDeviceLocked)
        assertTrue("$action must leave the main keyguard locked", keyguard.isKeyguardLocked)
        assertEquals("$action must leave the main display off", Display.STATE_OFF, displays.getDisplay(0).state)
    }
}
