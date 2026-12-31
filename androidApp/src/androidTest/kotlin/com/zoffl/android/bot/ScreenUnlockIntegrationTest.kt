package com.zoffl.android.bot

import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.stateful.settings.ScreenCredentialState

import com.zoffl.android.bot.result.assertSuccess

import org.koin.mp.KoinPlatform

import android.app.KeyguardManager
import android.app.UiAutomation
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.ParcelFileDescriptor
import android.os.Bundle
import android.hardware.display.DisplayManager
import android.provider.Settings
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import android.net.LocalSocket
import android.net.LocalSocketAddress
import java.io.File
import com.zoffl.android.bot.gateway.settings.CredentialKind
import com.zoffl.android.bot.stateful.device.AdbConnectionState
import com.zoffl.android.bot.stateful.settings.CredentialStatus
import com.zoffl.android.bot.stateful.settings.ScreenCredentials
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import androidx.test.filters.LargeTest
import android.os.Build
import com.zoffl.android.bot.gateway.device.DisplayPolicy

@LargeTest
class ScreenUnlockIntegrationTest {
    @get:Rule(order = 1)
    val helperCoverage = HiddenHelperCoverageRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext
    private val arguments = InstrumentationRegistry.getArguments()
    private val credentials = KoinPlatform.getKoin().get<ScreenCredentials>()

    @Test
    fun interactiveVisiblePinActionWakesAndUnlocks() = prove(CredentialKind.Pin, false)

    @Test
    fun interactiveVisibleAutoConfirmPinActionWakesAndUnlocks() = prove(CredentialKind.Pin, false, true)

    @Test
    fun interactiveVisiblePasswordActionPreservesSpacesAndPercent() = prove(CredentialKind.Password, false)

    @Test
    fun wrongPinBlocksRepeatedInteractiveActionsAndReconnect() = prove(CredentialKind.Pin, true)

    private fun prove(kind: CredentialKind, wrong: Boolean, autoConfirm: Boolean = false) = runBlocking {
        assumeTrue(Build.FINGERPRINT.contains("generic") || Build.MODEL.contains("sdk_gphone"))
        val keyguard = app.getSystemService(KeyguardManager::class.java)
        assertFalse("The disposable emulator already has a screen credential", keyguard.isDeviceSecure)
        var automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val secret = if (kind == CredentialKind.Pin) { if (autoConfirm) "827410" else "8274" } else "Phone 9%Test"
        val command = if (kind == CredentialKind.Pin) "set-pin" else "set-password"
        var previousAutoConfirm: Boolean? = null
        val owner = testDeviceControl().register(DisplayPolicy.PhysicalAllowed)
        val reply = "com.zoffl.android.bot.UNLOCK_PROOF_${UUID.randomUUID()}"
        val launched = CountDownLatch(1)
        var displayId = -1
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                displayId = intent.getIntExtra("displayId", -1)
                launched.countDown()
            }
        }
        app.registerReceiver(receiver, IntentFilter(reply), Context.RECEIVER_EXPORTED)
        val socketRetention = testDeviceSocketGateway().retain().assertSuccess()
        try {
            if (autoConfirm) {
                shell(automation, "input -d 0 keyevent 224")
                shell(automation, "wm dismiss-keyguard")
                waitForScreen(keyguard, false)
            }
            assertTrue("Could not configure the disposable credential", shell(automation, "locksettings $command '$secret'").contains("set to"))
            if (autoConfirm) {
                openScreenLockSettings(automation, secret)
                previousAutoConfirm = settingsNode(automation, "Auto-confirm unlock switch", ::autoConfirmSwitch).isChecked
                setAutoPinConfirm(automation, true)
            }
            shell(automation, "appops set ${app.packageName} SCHEDULE_EXACT_ALARM allow")
            credentials.save(kind, if (wrong) "138592" else secret).assertSuccess()
            if (testAdbConnection().state.value !is AdbConnectionState.Connected) helperCoverage.connect(arguments.getString("adbPort", "5555").toInt(), automation).assertSuccess()
            withTimeout(10000) { testDeviceControl().state.first { it is Readiness.Ready } }
            val warmOwner = testDeviceControl().register(DisplayPolicy.VirtualOnly)
            try {
                val warm = request(warmOwner, "intent", JSONObject()
                    .put("component", "${instrumentation.context.packageName}/com.zoffl.android.bot.HiddenLaunchActivity"))
                assertTrue(warm.toString(), warm.getBoolean("ok"))
                testDeviceControl().finish(warmOwner)
            } finally {
                testDeviceControl().unregister(warmOwner)
            }
            fun perform(): JSONObject = request(owner, "intent", JSONObject()
                .put("hidden", false).put("uri", Intent()
                    .setClassName(instrumentation.context.packageName, UnlockProbeActivity::class.java.name)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                    .putExtra("replyAction", reply).putExtra("replyPackage", app.packageName)
                    .toUri(Intent.URI_INTENT_SCHEME)))
            shell(automation, "input -d 0 keyevent 223")
            waitForScreen(keyguard, true)
            UiAutomation::class.java.getMethod("destroy").invoke(automation)
            val result = perform()
            if (wrong) {
                assertFalse(result.toString(), result.getBoolean("ok"))
                assertTrue(credentials.state.value is Readiness.Partial)
                assertFalse(perform().getBoolean("ok"))
                helperCoverage.disconnect().assertSuccess()
                helperCoverage.reconnect(arguments.getString("adbPort", "5555").toInt()).assertSuccess()
                withTimeout(10000) { testDeviceControl().state.first { it is Readiness.Ready } }
                assertFalse(perform().getBoolean("ok"))
                assertEquals(1L, launched.count)
                assertTrue(keyguard.isDeviceLocked)
            } else {
                assertTrue(result.toString(), result.getBoolean("ok"))
                assertTrue("The interactive fixture did not launch", launched.await(5, TimeUnit.SECONDS))
                assertEquals("The interactive fixture must run on the physical display", 0, displayId)
                assertFalse(keyguard.isDeviceLocked)
                assertFalse(keyguard.isKeyguardLocked)
                assertEquals(Display.STATE_ON, app.getSystemService(DisplayManager::class.java).getDisplay(0).state)
                assertEquals(Readiness.Ready(ScreenCredentialState(kind)), credentials.state.value)
            }
        } finally {
            testDeviceSocketGateway().release(socketRetention)
            testDeviceControl().unregister(owner)
            app.unregisterReceiver(receiver)
            automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
            try {
                previousAutoConfirm?.let { enabled ->
                    openScreenLockSettings(automation, secret)
                    setAutoPinConfirm(automation, enabled)
                }
            } finally {
                if (keyguard.isDeviceSecure) assertTrue("Could not clear the disposable credential", shell(automation, "locksettings clear --old '$secret'").contains("cleared"))
                credentials.remove().assertSuccess()
                shell(automation, "input -d 0 keyevent 223")
                withTimeout(5000) {
                    while (app.getSystemService(DisplayManager::class.java).getDisplay(0).state != Display.STATE_OFF) delay(50)
                }
                shell(automation, "input -d 0 keyevent 224")
                withTimeout(5000) {
                    while (keyguard.isDeviceSecure || keyguard.isDeviceLocked ||
                        app.getSystemService(DisplayManager::class.java).getDisplay(0).state != Display.STATE_ON) delay(50)
                }
                shell(automation, "wm dismiss-keyguard")
                waitForScreen(keyguard, false)
            }
        }
    }

    private suspend fun openScreenLockSettings(automation: UiAutomation, secret: String) {
        automation.serviceInfo = automation.serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
        }
        val flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        shell(automation, "am force-stop com.android.settings")
        val opened = shell(automation, "am start -W --display 0 -a ${Settings.ACTION_SECURITY_SETTINGS} -f $flags")
        assertTrue("Could not open screen lock settings: $opened", opened.contains("Status: ok"))
        for (title in listOf("Device unlock", "Screen lock")) {
            val control = settingsNode(automation, "Clickable $title") { root -> root.findAccessibilityNodeInfosByText(title)
                .filter { it.text?.toString() == title && it.isVisibleToUser }.firstNotNullOfOrNull(::clickableAncestor) }
            assertTrue("Could not open $title", control.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        }
        val editor = settingsNode(automation, "PIN confirmation") { root ->
            root.findAccessibilityNodeInfosByViewId("com.android.settings:id/password_entry").firstOrNull { it.isVisibleToUser }
        }
        if (!editor.isFocused) assertTrue(editor.performAction(AccessibilityNodeInfo.ACTION_FOCUS))
        assertTrue(editor.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, secret)
        }))
        settingsNode(automation, "Complete PIN confirmation") { root ->
            root.findAccessibilityNodeInfosByViewId("com.android.settings:id/password_entry").firstOrNull { it.text?.length == secret.length }
        }
        shell(automation, "input -d 0 keyevent 66")
        settingsNode(automation, "Auto-confirm unlock switch", ::autoConfirmSwitch)
    }

    private fun autoConfirmSwitch(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var row = root.findAccessibilityNodeInfosByText("Auto-confirm unlock").firstOrNull { it.text?.toString() == "Auto-confirm unlock" && it.isVisibleToUser }
        while (row != null) {
            row.findAccessibilityNodeInfosByViewId("com.android.settings:id/switchWidget").singleOrNull()?.let { return it }
            row = row.parent
        }
        return null
    }

    private suspend fun setAutoPinConfirm(automation: UiAutomation, enabled: Boolean) {
        val control = settingsNode(automation, "Auto-confirm unlock switch", ::autoConfirmSwitch)
        assertTrue(control.isEnabled)
        if (control.isChecked != enabled) {
            val target = settingsNode(automation, "Clickable Auto-confirm unlock") { root -> autoConfirmSwitch(root)?.let(::clickableAncestor) }
            assertTrue("Could not change Auto-confirm unlock", target.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        }
        settingsNode(automation, "Auto-confirm unlock=$enabled") { root -> autoConfirmSwitch(root)?.takeIf { it.isChecked == enabled } }
    }

    private fun clickableAncestor(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var target: AccessibilityNodeInfo? = node
        while (target != null) {
            if (target.isClickable && target.isEnabled) return target
            target = target.parent
        }
        return null
    }

    private suspend fun settingsNode(automation: UiAutomation, description: String, find: (AccessibilityNodeInfo) -> AccessibilityNodeInfo?): AccessibilityNodeInfo {
        return checkNotNull(withTimeoutOrNull(10000) {
            var node = settingsRoots(automation).firstNotNullOfOrNull(find)
            while (node == null) { delay(50); node = settingsRoots(automation).firstNotNullOfOrNull(find) }
            node
        }) { "Missing Settings control: $description" }
    }

    private fun settingsRoots(automation: UiAutomation): List<AccessibilityNodeInfo> {
        val active = automation.rootInActiveWindow
        val displayZero = automation.windows.orEmpty()
            .filter { it.displayId == Display.DEFAULT_DISPLAY }
            .mapNotNull { it.root }
            .filter { it.packageName == "com.android.settings" }
        return if (active != null) listOf(active) + displayZero else displayZero
    }

    private suspend fun waitForScreen(keyguard: KeyguardManager, locked: Boolean) {
        fun ready(): Boolean = keyguard.isDeviceLocked == locked && keyguard.isKeyguardLocked == locked &&
            app.getSystemService(DisplayManager::class.java).getDisplay(0).state == if (locked) Display.STATE_OFF else Display.STATE_ON
        val completed = withTimeoutOrNull(5000) { while (!ready()) delay(50); true }
        assertEquals("Expected locked=$locked. Device locked=${keyguard.isDeviceLocked}, keyguard=${keyguard.isKeyguardLocked}, secure=${keyguard.isDeviceSecure}, display=${app.getSystemService(DisplayManager::class.java).getDisplay(0).state}", true, completed)
    }

    private fun request(owner: String, command: String, args: JSONObject): JSONObject = LocalSocket().use { socket ->
        socket.connect(LocalSocketAddress(File(app.filesDir, "device-control/control.sock").absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
        socket.soTimeout = 50000
        val request = JSONObject().put("id", UUID.randomUUID().toString()).put("owner", owner)
            .put("command", command).put("args", args).put("timeoutMs", 45000)
        socket.outputStream.write((request.toString() + "\n").toByteArray())
        socket.outputStream.flush()
        JSONObject(socket.inputStream.bufferedReader().readLine())
    }

    private fun shell(automation: UiAutomation, command: String): String {
        val pipes = automation.executeShellCommandRw("sh")
        ParcelFileDescriptor.AutoCloseOutputStream(pipes[1]).bufferedWriter().use {
            it.write(command)
            it.newLine()
        }
        return ParcelFileDescriptor.AutoCloseInputStream(pipes[0]).bufferedReader().use { it.readText() }
    }
}
