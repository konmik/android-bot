package com.zoffl.android.bot

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.UiAutomation
import android.graphics.Rect
import android.net.ConnectivityManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.filters.LargeTest
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.android.bot.gateway.device.AdbPairingClient
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.gateway.device.IntentLaunchSpec
import org.koin.mp.KoinPlatform
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.device.AdbConnectionState
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import kotlin.time.Duration.Companion.seconds
import com.zoffl.android.bot.stateful.device.generation

@LargeTest
class AdbOfflineControlTest {
    @get:Rule
    val helperCoverage = HiddenHelperCoverageRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext
    private val automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)

    @Test
    fun pairedControlSurvivesWirelessDebuggingAndAllNetworkConnectionsStopping() = runBlocking {
        if (Build.VERSION.SDK_INT >= 37) automation.grantRuntimePermission(app.packageName, "android.permission.ACCESS_LOCAL_NETWORK")
        automation.serviceInfo = automation.serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        testAdbSetup().start()
        helperCoverage.disconnect().assertSuccess()
        val classpath = listOf(app.applicationInfo.sourceDir, instrumentation.context.applicationInfo.sourceDir).joinToString(":")
        val owner = testDeviceControl().register(DisplayPolicy.VirtualOnly)
        val wifi = shell("settings get global wifi_on").trim()
        val data = shell("settings get global mobile_data").trim()
        val usbDebugging = shell("settings get global adb_enabled").trim()
        try {
            withNativePairingServer(app, automation, classpath, requirePairingSuccess = true, bodyTimeout = 60.seconds) { endpoint ->
                KoinPlatform.getKoin().get<AdbPairingClient>().pair(endpoint.pairingPort, endpoint.code).assertSuccess()
                helperCoverage.connect(endpoint.connectionPort, automation).assertSuccess()
                automation.adoptShellPermissionIdentity("android.permission.MANAGE_DEBUGGING", "android.permission.ACCESS_NETWORK_STATE")
                val connectivity = app.getSystemService(ConnectivityManager::class.java)
                val hidden = testHiddenApps()
                hidden.launch(owner, DisplayPolicy.VirtualOnly, IntentLaunchSpec(
                    component = "${instrumentation.context.packageName}/com.zoffl.android.bot.AdbControlActivity",
                )).assertSuccess()
                val generation = testAdbConnection().state.value.generation
                val pid = helperPid()
                try {
                    shell("settings put global adb_wifi_enabled 0")
                    shell("svc data disable")
                    shell("svc wifi disable")
                    withTimeout(15.seconds) {
                        while (connectivity.activeNetwork != null || shell("settings get global wifi_on").trim() != "0") delay(100)
                    }
                    assertEquals("0", shell("settings get global adb_wifi_enabled").trim())
                    assertEquals(usbDebugging, shell("settings get global adb_enabled").trim())
                    testAdbTransport().displayGeometry(owner).assertSuccess()
                    val frame = hidden.capture(owner, DisplayPolicy.VirtualOnly).assertSuccess()
                    assertTrue(frame.width > 0)
                    assertTrue(frame.height > 0)
                    val display = frame.geometry.displayId
                    withTimeout(10.seconds) {
                        while (node(display, "Tap target") == null) delay(100)
                    }
                    val bounds = Rect().also(checkNotNull(node(display, "Tap target"))::getBoundsInScreen)
                    hidden.swipe(owner, DisplayPolicy.VirtualOnly, "tap",
                        bounds.exactCenterX(), bounds.exactCenterY(), bounds.exactCenterX(), bounds.exactCenterY(), 80, frame.geometry).assertSuccess()
                    withTimeout(10.seconds) {
                        while (node(display, "Taps 1") == null) delay(100)
                    }
                    assertTrue(testAdbConnection().state.value is AdbConnectionState.Connected)
                    assertEquals(generation, testAdbConnection().state.value.generation)
                    assertEquals(pid, helperPid())
                    shell("svc wifi enable")
                    withTimeout(15.seconds) {
                        while (connectivity.activeNetwork == null) delay(100)
                    }
                    testAdbTransport().displayGeometry(owner).assertSuccess()
                    hidden.capture(owner, DisplayPolicy.VirtualOnly).assertSuccess()
                    assertEquals(generation, testAdbConnection().state.value.generation)
                    assertEquals(pid, helperPid())
                    helperCoverage.disconnect().assertSuccess()
                    withTimeout(10.seconds) {
                        while (helperPids().isNotEmpty()) delay(100)
                    }
                    assertFalse(testAdbConnection().state.value is AdbConnectionState.Connected)
                } finally {
                    helperCoverage.disconnect().assertSuccess()
                    shell("svc wifi ${if (wifi == "1" || wifi == "2") "enable" else "disable"}")
                    shell("svc data ${if (data == "1") "enable" else "disable"}")
                }
            }
        } finally {
            testDeviceControl().unregister(owner)
        }
    }

    private fun node(display: Int, text: String): AccessibilityNodeInfo? =
        automation.windowsOnAllDisplays[display].orEmpty().asSequence().mapNotNull { it.root }
            .flatMap { it.findAccessibilityNodeInfosByText(text).asSequence() }.firstOrNull { it.text?.toString() == text }

    private fun helperPid(): Int = helperPids().single()

    private fun helperPids(): List<Int> = shell("ps -A -o PID,ARGS").lineSequence().mapNotNull { line ->
        val fields = line.trim().split(Regex("\\s+"), limit = 2)
        fields.firstOrNull()?.toIntOrNull()?.takeIf {
            fields.size == 2 && fields[1].split(Regex("\\s+")).contains("com.zoffl.android.bot.handler.device.HiddenAppServer")
        }
    }.toList()

    private fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
        automation.executeShellCommand(command)
    ).bufferedReader().use { it.readText() }
}
