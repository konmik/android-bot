package com.zoffl.mybot

import android.app.KeyguardManager
import android.app.UiAutomation
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.accessibilityservice.AccessibilityServiceInfo
import com.zoffl.mybot.stateful.settings.CredentialKind
import android.os.ParcelFileDescriptor
import android.view.Display
import androidx.test.filters.LargeTest
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.gateway.device.DeviceAdbBackend
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.stateful.device.DeviceOwnerPolicies
import com.zoffl.mybot.util.assertSuccess
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.koin.mp.KoinPlatform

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
        val koin = KoinPlatform.getKoin()
        val policies = koin.get<DeviceOwnerPolicies>()
        val backend = koin.get<DeviceAdbBackend>()
        val owner = policies.register(DisplayPolicy.PhysicalAllowed)
        val keyguard = app.getSystemService(KeyguardManager::class.java)
        val displays = app.getSystemService(DisplayManager::class.java)
        val component = "${instrumentation.context.packageName}/com.zoffl.mybot.HiddenLaunchActivity"
        try {
            ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand("input -d 0 keyevent 223"))
                .use { it.readBytes() }
            withTimeout(5000) {
                while (!keyguard.isDeviceLocked || !keyguard.isKeyguardLocked || displays.getDisplay(0).state != Display.STATE_OFF) delay(50)
            }
            UiAutomation::class.java.getMethod("destroy").invoke(automation)

            val launched = backend.execute(owner, "intent", buildJsonObject {
                put("component", component)
                put("hidden", true)
            }).assertSuccess().jsonObject
            val hiddenDisplay = launched.getValue("displayId").jsonPrimitive.int
            assertTrue("The app must launch on a hidden display", hiddenDisplay > 0)
            assertMainScreenLocked("hidden launch", keyguard, displays)

            val screenshot = backend.execute(owner, "screenshot", buildJsonObject {}).assertSuccess().jsonObject
            assertEquals(hiddenDisplay, screenshot.getValue("displayId").jsonPrimitive.int)
            assertMainScreenLocked("hidden screenshot", keyguard, displays)

            backend.execute(owner, "press", buildJsonObject { put("action", "back") }).assertSuccess()
            assertMainScreenLocked("hidden back", keyguard, displays)

            val inspection = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
            inspection.serviceInfo = inspection.serviceInfo.apply { flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS }
            for (window in inspection.windows) instrumentation.sendStatus(0, Bundle().apply { putString("window", "display=${window.displayId} focused=${window.isFocused} package=${window.root?.packageName}") })
            UiAutomation::class.java.getMethod("destroy").invoke(inspection)
            testHiddenApps().unlockScreen(owner, CredentialKind.Pin, "8274".toCharArray()).assertSuccess()
            backend.execute(owner, "intent", buildJsonObject {
                put("component", component)
                put("hidden", false)
            }).assertSuccess()
            assertFalse("A visible launch must unlock the device", keyguard.isDeviceLocked)
            assertFalse("A visible launch must dismiss the main keyguard", keyguard.isKeyguardLocked)
            assertEquals(Display.STATE_ON, displays.getDisplay(0).state)
        } finally {
            testHiddenApps().release(owner)
            policies.remove(owner)
            backend.forget(owner)
        }
    }

    private fun assertMainScreenLocked(action: String, keyguard: KeyguardManager, displays: DisplayManager) {
        assertTrue("$action must leave the device locked", keyguard.isDeviceLocked)
        assertTrue("$action must leave the main keyguard locked", keyguard.isKeyguardLocked)
        assertEquals("$action must leave the main display off", Display.STATE_OFF, displays.getDisplay(0).state)
    }
}
