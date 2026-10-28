package com.zoffl.mybot

import android.app.UiAutomation
import android.accessibilityservice.AccessibilityServiceInfo
import android.view.accessibility.AccessibilityNodeInfo
import android.graphics.Rect
import android.os.SystemClock
import android.content.Intent
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.device.DeviceControl
import com.zoffl.mybot.device.AdbSetup
import com.zoffl.mybot.device.AdbConnection
import com.zoffl.mybot.device.HiddenApps
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.util.UUID

@androidx.test.filters.LargeTest
class AdbDeviceControlTest {
    @get:Rule
    val screenCredential = DisposableScreenCredentialRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext
    private val automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)

    private fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).bufferedReader().use { it.readText() }

    private fun request(owner: String, command: String, args: JSONObject = JSONObject()): JSONObject {
        return LocalSocket().use { socket ->
            socket.connect(LocalSocketAddress(java.io.File(app.filesDir, "device-control/control.sock").path, LocalSocketAddress.Namespace.FILESYSTEM))
            socket.soTimeout = 25000
            socket.outputStream.write((JSONObject().put("id", UUID.randomUUID().toString()).put("owner", owner).put("command", command).put("timeoutMs", 20000).put("args", args).toString() + "\n").toByteArray())
            JSONObject(socket.inputStream.bufferedReader().readLine())
        }
    }

    private fun success(owner: String, command: String, args: JSONObject = JSONObject()): JSONObject {
        val response = request(owner, command, args)
        assertTrue(response.toString(), response.getBoolean("ok"))
        return response.getJSONObject("result")
    }

    private fun await(message: () -> String = { "Expected device state was not observed" }, predicate: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 10000
        while (!predicate() && SystemClock.uptimeMillis() < deadline) Thread.sleep(100)
        assertTrue(message(), predicate())
    }

    private fun find(root: AccessibilityNodeInfo?, predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (root == null || predicate(root)) return root
        for (index in 0 until root.childCount) find(root.getChild(index), predicate)?.let { return it }
        return null
    }

    private fun node(display: Int, predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? =
        automation.windowsOnAllDisplays[display].orEmpty().asSequence().mapNotNull { find(it.root, predicate) }.firstOrNull()

    private fun tap(owner: String, display: Int, value: String, description: Boolean = false, long: Boolean = false) {
        val frame = success(owner, "screenshot")
        val target = node(display) { if (description) it.contentDescription?.toString() == value else it.text?.toString() == value }
        assertNotNull("Missing target $value", target)
        val bounds = Rect().also(target!!::getBoundsInScreen)
        success(owner, if (long) "long-press" else "tap", JSONObject().put("screenshotId", frame.getString("screenshotId"))
            .put("x", bounds.exactCenterX() / frame.getDouble("scaleX")).put("y", bounds.exactCenterY() / frame.getDouble("scaleY")))
    }

    @Test
    fun adbControlsVisibleAndHiddenScreensWithAccessibilityDisabled() = runBlocking {
        automation.serviceInfo = automation.serviceInfo.apply { flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS }
        val oldServices = shell("settings get secure enabled_accessibility_services").trim()
        val oldEnabled = shell("settings get secure accessibility_enabled").trim()
        val owner = DeviceControl.register(com.zoffl.mybot.device.DisplayPolicy.PhysicalAllowed)
        try {
            cleanupFixtures()
            shell("settings delete secure enabled_accessibility_services")
            shell("settings put secure accessibility_enabled 0")
            DeviceControl.start(app)
            val port = InstrumentationRegistry.getArguments().getString("adbPort", "5555").toInt()
            supervisorScope {
                var authorized = false
                val connection = async(Dispatchers.IO) { AdbSetup.connect(port) }
                while (!connection.isCompleted) {
                    val root = automation.rootInActiveWindow
                    if (find(root) { it.text?.toString() == "Allow USB debugging?" } != null) {
                        find(root) { it.isCheckable && !it.isChecked }?.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                        if (find(root) { it.text?.toString() == "Allow" }?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) authorized = true
                    }
                    delay(100)
                }
                try { connection.await() } catch (error: Exception) { if (!authorized) throw error; AdbSetup.connect(port) }
            }
            await { DeviceControl.connected.value }
            val previousIme = mainIme()
            for (hidden in listOf(false, true)) {
                success(owner, "intent", JSONObject().put("hidden", hidden).put("component", "${instrumentation.context.packageName}/com.zoffl.mybot.AdbControlActivity"))
                val frame = success(owner, "screenshot")
                assertEquals(hidden, frame.getInt("displayId") != 0)
                assertTrue(frame.getInt("width") > 0)
                val display = frame.getInt("displayId")
                await { node(display) { it.contentDescription?.toString() == "ADB editor" } != null }
                val lifecycle = node(display) { it.contentDescription?.toString() == "Activity lifecycle" }?.text?.toString()
                assertNotNull(lifecycle)
                if (hidden) assertEquals("replacement", node(0) { it.contentDescription?.toString() == "ADB editor" }?.text?.toString())
                val unfocused = request(owner, "type", JSONObject().put("value", "must not type"))
                assertFalse(unfocused.toString(), unfocused.getBoolean("ok"))
                assertEquals(unfocused.toString(), "not_found", unfocused.getJSONObject("error").getString("code"))
                assertEquals(lifecycle, node(display) { it.contentDescription?.toString() == "Activity lifecycle" }?.text?.toString())
                tap(owner, display, "ADB editor", description = true)
                success(owner, "wait", JSONObject().put("idle", true).put("quietMs", 100))
                for (value in listOf("old value", "\u4f60\u597d\nSecond line", "", "replacement")) {
                    val typed = request(owner, "type", JSONObject().put("value", value))
                    assertTrue("hidden=$hidden valueLength=${value.length} $typed", typed.getBoolean("ok"))
                    try {
                        await { node(display) { it.contentDescription?.toString() == "ADB editor" }?.text?.toString().orEmpty() == value }
                    } catch (error: AssertionError) {
                        throw AssertionError("hidden=$hidden valueLength=${value.length} observed=" + node(display) { it.contentDescription?.toString() == "ADB editor" }?.text, error)
                    }
                    if (hidden) assertEquals("replacement", node(0) { it.contentDescription?.toString() == "ADB editor" }?.text?.toString())
                    assertEquals(lifecycle, node(display) { it.contentDescription?.toString() == "Activity lifecycle" }?.text?.toString())
                }
                success(owner, "editor-action")
                await { node(display) { it.text?.toString() == "Editor action 3" } != null }
                assertEquals(lifecycle, node(display) { it.contentDescription?.toString() == "Activity lifecycle" }?.text?.toString())
                await({ "hidden=$hidden expectedIme=$previousIme observedIme=" + mainIme() }) {
                    mainIme() == previousIme
                }
                tap(owner, display, "Open popup")
                await { node(display) { it.contentDescription?.toString() == "Popup editor" } != null }
                tap(owner, display, "Popup editor", description = true)
                success(owner, "type", JSONObject().put("value", "Popup \u4f60\u597d\nSecond line"))
                try {
                    await { node(display) { it.contentDescription?.toString() == "Popup editor" }?.text?.toString() == "Popup \u4f60\u597d\nSecond line" }
                } catch (error: AssertionError) {
                    throw AssertionError("hidden=$hidden popup=" + node(display) { it.contentDescription?.toString() == "Popup editor" }?.text, error)
                }
                success(owner, "editor-action")
                await { node(display) { it.text?.toString() == "Popup action 3" } != null }
                await { mainIme() == previousIme }
                await { node(display) { it.contentDescription?.toString() == "Popup editor" } == null }
                await { node(display) { it.contentDescription?.toString() == "ADB editor" } != null }
                assertEquals("replacement", node(display) { it.contentDescription?.toString() == "ADB editor" }?.text?.toString())
                assertEquals(lifecycle, node(display) { it.contentDescription?.toString() == "Activity lifecycle" }?.text?.toString())
                success(owner, "wait", JSONObject().put("idle", true).put("quietMs", 300))
                tap(owner, display, "Tap target")
                await { node(display) { it.text?.toString() == "Taps 1" } != null }
                tap(owner, display, "Tap target", long = true)
                await { node(display) { it.text?.toString() == "Held" } != null }
                val outside = request(owner, "tap", JSONObject().put("screenshotId", frame.getString("screenshotId")).put("x", frame.getInt("width")).put("y", 0))
                assertEquals("invalid_arguments", outside.getJSONObject("error").getString("code"))
                if (hidden) {
                    val keyboardShown = automation.windowsOnAllDisplays[display].orEmpty().any { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD }
                    success(owner, "press", JSONObject().put("action", "back"))
                    await {
                        node(display) { it.contentDescription?.toString() == "ADB editor" } == null ||
                            keyboardShown && automation.windowsOnAllDisplays[display].orEmpty().none { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD }
                    }
                }
            }
            success(owner, "intent", JSONObject().put("component", "${instrumentation.context.packageName}/com.zoffl.mybot.AdbControlActivity"))
            await { node(0) { it.contentDescription?.toString() == "ADB editor" } != null }
            tap(owner, 0, "ADB editor", description = true)
            success(owner, "type", JSONObject().put("value", "before Stop"))
            await { node(0) { it.contentDescription?.toString() == "ADB editor" }?.text?.toString() == "before Stop" }
            val blocked = java.util.concurrent.CountDownLatch(1)
            val release = java.util.concurrent.CountDownLatch(1)
            val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
            try {
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    blocked.countDown()
                    release.await(10, java.util.concurrent.TimeUnit.SECONDS)
                }
                assertTrue(blocked.await(2, java.util.concurrent.TimeUnit.SECONDS))
                val pending = executor.submit<JSONObject> { request(owner, "type", JSONObject().put("value", "must not appear")) }
                await { shell("settings get secure default_input_method").trim() == android.content.ComponentName(app.packageName, "com.zoffl.mybot.device.AdbInputMethod").flattenToShortString() }
                DeviceControl.stop()
                release.countDown()
                val cancelled = pending.get(10, java.util.concurrent.TimeUnit.SECONDS)
                assertFalse(cancelled.toString(), cancelled.getBoolean("ok"))
                assertEquals(cancelled.toString(), "cancelled", cancelled.getJSONObject("error").getString("code"))
                AdbSetup.connect(port)
                await { DeviceControl.connected.value }
                DeviceControl.resume(owner)
                success(owner, "intent", JSONObject().put("component", "${instrumentation.context.packageName}/com.zoffl.mybot.AdbControlActivity"))
                await { shell("settings get secure default_input_method").trim() == previousIme }
                assertEquals("before Stop", node(0) { it.contentDescription?.toString() == "ADB editor" }?.text?.toString())
                tap(owner, 0, "ADB editor", description = true)
                success(owner, "type", JSONObject().put("value", "after reconnect"))
                await { node(0) { it.contentDescription?.toString() == "ADB editor" }?.text?.toString() == "after reconnect" }
                assertEquals(previousIme, shell("settings get secure default_input_method").trim())
            } finally {
                release.countDown()
                executor.shutdownNow()
            }
        } finally {
            DeviceControl.unregister(owner)
            AdbSetup.disconnect()
            cleanupFixtures()
            if (oldServices == "null") shell("settings delete secure enabled_accessibility_services") else shell("settings put secure enabled_accessibility_services '$oldServices'")
            if (oldEnabled == "null") shell("settings delete secure accessibility_enabled") else shell("settings put secure accessibility_enabled $oldEnabled")
        }
    }

    private fun mainIme(): String {
        val saved = shell("settings get secure default_device_input_method").trim()
        return saved.takeUnless { it.isEmpty() || it == "null" }
            ?: shell("settings get secure default_input_method").trim()
    }

    private fun cleanupFixtures() {
        val result = shell("am start -W -f 0x18000000 -n ${instrumentation.context.packageName}/com.zoffl.mybot.AdbControlActivity --ez cleanup true")
        assertFalse(result, result.contains("Error:"))
        await {
            !Regex("(?:cmp=|mActivityComponent=)${Regex.escape(instrumentation.context.packageName)}/com\\.zoffl\\.mybot\\.AdbControlActivity\\b")
                .containsMatchIn(shell("dumpsys activity activities"))
        }
    }
}
