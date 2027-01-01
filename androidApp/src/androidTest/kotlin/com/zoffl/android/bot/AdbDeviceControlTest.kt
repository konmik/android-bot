package com.zoffl.android.bot

import com.zoffl.android.bot.stateful.readiness.Readiness

import com.zoffl.android.bot.result.assertSuccess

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
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.util.UUID
import androidx.test.filters.LargeTest
import java.io.File
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import android.view.accessibility.AccessibilityWindowInfo
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import android.os.Handler
import android.os.Looper
import java.util.concurrent.TimeUnit
import android.content.ComponentName
import android.hardware.display.DisplayManager
import android.util.DisplayMetrics
import android.view.Display
import android.view.inputmethod.EditorInfo
import kotlin.math.roundToInt
import com.zoffl.android.bot.stateful.device.generation

@LargeTest
class AdbDeviceControlTest {
    @get:Rule(order = 1)
    val helperCoverage = HiddenHelperCoverageRule()

    @get:Rule(order = 0)
    val screenCredential = DisposableScreenCredentialRule()

    @get:Rule(order = 2)
    val handwriting = withoutStylusHandwriting()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext
    private var automation: UiAutomation = acquireAutomation()

    private fun acquireAutomation(): UiAutomation =
        instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES).apply {
            serviceInfo = serviceInfo.apply { flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS }
        }

    private fun <T> withoutAutomation(hidden: Boolean, display: Int, block: () -> T): T {
        if (!hidden) return block()
        UiAutomation::class.java.getMethod("destroy").invoke(automation)
        return try {
            block()
        } finally {
            automation = acquireAutomation()
            await { automation.windowsOnAllDisplays[display].orEmpty().isNotEmpty() }
        }
    }

    private fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).bufferedReader().use { it.readText() }

    private fun request(owner: String, command: String, args: JSONObject = JSONObject()): JSONObject {
        return LocalSocket().use { socket ->
            socket.connect(LocalSocketAddress(File(app.filesDir, "device-control/control.sock").path, LocalSocketAddress.Namespace.FILESYSTEM))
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
        val owner = testDeviceControl().register(DisplayPolicy.PhysicalAllowed)
        val socketRetention = testDeviceSocketGateway().retain().assertSuccess()
        try {
            cleanupFixtures()
            shell("settings delete secure enabled_accessibility_services")
            shell("settings put secure accessibility_enabled 0")
            val port = InstrumentationRegistry.getArguments().getString("adbPort", "5555").toInt()
            helperCoverage.connect(port, automation).assertSuccess()
            await { testDeviceControl().state.value is Readiness.Ready }
            val previousIme = mainIme()
            val displayManager = app.getSystemService(DisplayManager::class.java)
            var physicalScreenshot: Pair<Int, Int>? = null
            for (hidden in listOf(false, true)) {
                success(owner, "intent", JSONObject().put("hidden", hidden).put("component", "${instrumentation.context.packageName}/com.zoffl.android.bot.AdbControlActivity"))
                val results = success(owner, "batch", JSONObject().put("actions", JSONArray()
                    .put(JSONObject().put("command", "wait").put("args", JSONObject().put("idle", true).put("quietMs", 50)).put("timeoutMs", 5000))
                    .put(JSONObject().put("command", "screenshot").put("timeoutMs", 5000)))).getJSONArray("results")
                assertEquals(2, results.length())
                assertEquals("wait", results.getJSONObject(0).getString("command"))
                assertEquals("screenshot", results.getJSONObject(1).getString("command"))
                val frame = results.getJSONObject(1).getJSONObject("result")
                assertEquals(hidden, frame.getInt("displayId") != 0)
                assertTrue(frame.getInt("width") > 0)
                val display = frame.getInt("displayId")
                if (!hidden) {
                    physicalScreenshot = frame.getInt("width") to frame.getInt("height")
                } else {
                    val (expectedWidth, expectedHeight) = physicalScreenshot!!
                    assertEquals(expectedWidth, frame.getInt("screenWidth"))
                    assertEquals(expectedHeight, frame.getInt("screenHeight"))
                    assertEquals(expectedWidth, frame.getInt("width"))
                    assertEquals(expectedHeight, frame.getInt("height"))
                    assertEquals(1.0, frame.getDouble("scaleX"), 0.0)
                    assertEquals(1.0, frame.getDouble("scaleY"), 0.0)
                    val defaultDisplay = displayManager.getDisplay(Display.DEFAULT_DISPLAY)
                    val virtualDisplay = displayManager.getDisplay(display)
                    assertNotNull(defaultDisplay)
                    assertNotNull(virtualDisplay)
                    val defaultMetrics = DisplayMetrics().also { defaultDisplay!!.getRealMetrics(it) }
                    val virtualMetrics = DisplayMetrics().also { virtualDisplay!!.getRealMetrics(it) }
                    val expectedScale = minOf(1.0, 720.0 / minOf(defaultMetrics.widthPixels, defaultMetrics.heightPixels))
                    val expectedDensityDpi = (defaultMetrics.densityDpi * expectedScale).roundToInt().coerceAtLeast(1)
                    assertEquals(expectedDensityDpi, virtualMetrics.densityDpi)
                }
                await { node(display) { it.contentDescription?.toString() == "ADB editor" } != null }
                val lifecycle = node(display) { it.contentDescription?.toString() == "Activity lifecycle" }?.text?.toString()
                assertNotNull(lifecycle)
                if (hidden) assertEquals("replacement", node(0) { it.contentDescription?.toString() == "ADB editor" }?.text?.toString())
                val unfocused = withoutAutomation(hidden, display) { request(owner, "type", JSONObject().put("value", "must not type")) }
                assertFalse(unfocused.toString(), unfocused.getBoolean("ok"))
                assertEquals(unfocused.toString(), "not_found", unfocused.getJSONObject("error").getString("code"))
                assertEquals(lifecycle, node(display) { it.contentDescription?.toString() == "Activity lifecycle" }?.text?.toString())
                tap(owner, display, "ADB editor", description = true)
                success(owner, "wait", JSONObject().put("idle", true).put("quietMs", 100))
                for (value in listOf("old value", "\u4f60\u597d\nSecond line", "", "replacement")) {
                    val typed = withoutAutomation(hidden, display) { request(owner, "type", JSONObject().put("value", value)) }
                    assertTrue("hidden=$hidden valueLength=${value.length} $typed", typed.getBoolean("ok"))
                    try {
                        await { node(display) { it.contentDescription?.toString() == "ADB editor" }?.text?.toString().orEmpty() == value }
                    } catch (error: AssertionError) {
                        throw AssertionError("hidden=$hidden valueLength=${value.length} observed=" + node(display) { it.contentDescription?.toString() == "ADB editor" }?.text, error)
                    }
                    if (hidden) assertEquals("replacement", node(0) { it.contentDescription?.toString() == "ADB editor" }?.text?.toString())
                    assertEquals(lifecycle, node(display) { it.contentDescription?.toString() == "Activity lifecycle" }?.text?.toString())
                }
                val expectedAction = if (hidden) EditorInfo.IME_ACTION_UNSPECIFIED else EditorInfo.IME_ACTION_SEARCH
                withoutAutomation(hidden, display) { success(owner, "editor-action") }
                await { node(display) { it.text?.toString() == "Editor action $expectedAction" } != null }
                assertEquals(lifecycle, node(display) { it.contentDescription?.toString() == "Activity lifecycle" }?.text?.toString())
                await({ "hidden=$hidden expectedIme=$previousIme observedIme=" + mainIme() }) {
                    mainIme() == previousIme
                }
                tap(owner, display, "Open popup")
                await { node(display) { it.contentDescription?.toString() == "Popup editor" } != null }
                tap(owner, display, "Popup editor", description = true)
                withoutAutomation(hidden, display) { success(owner, "type", JSONObject().put("value", "Popup \u4f60\u597d\nSecond line")) }
                try {
                    await { node(display) { it.contentDescription?.toString() == "Popup editor" }?.text?.toString() == "Popup \u4f60\u597d\nSecond line" }
                } catch (error: AssertionError) {
                    throw AssertionError("hidden=$hidden popup=" + node(display) { it.contentDescription?.toString() == "Popup editor" }?.text, error)
                }
                withoutAutomation(hidden, display) { success(owner, "editor-action") }
                await { node(display) { it.text?.toString() == "Popup action $expectedAction" } != null }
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
                    val keyboardShown = automation.windowsOnAllDisplays[display].orEmpty().any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
                    success(owner, "press", JSONObject().put("action", "back"))
                    await {
                        node(display) { it.contentDescription?.toString() == "ADB editor" } == null ||
                            keyboardShown && automation.windowsOnAllDisplays[display].orEmpty().none { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
                    }
                }
            }
            success(owner, "intent", JSONObject().put("hidden", false).put("component", "${instrumentation.context.packageName}/com.zoffl.android.bot.AdbControlActivity"))
            await { node(0) { it.contentDescription?.toString() == "ADB editor" } != null }
            tap(owner, 0, "ADB editor", description = true)
            success(owner, "type", JSONObject().put("value", "before Stop"))
            await { node(0) { it.contentDescription?.toString() == "ADB editor" }?.text?.toString() == "before Stop" }
            val generation = testAdbConnection().state.value.generation
            val blocked = CountDownLatch(1)
            val release = CountDownLatch(1)
            val executor = Executors.newSingleThreadExecutor()
            try {
                Handler(Looper.getMainLooper()).post {
                    blocked.countDown()
                    release.await(10, TimeUnit.SECONDS)
                }
                assertTrue(blocked.await(2, TimeUnit.SECONDS))
                val pending = executor.submit<JSONObject> { request(owner, "type", JSONObject().put("value", "must not appear")) }
                await { shell("settings get secure default_input_method").trim() == ComponentName(app.packageName, "com.zoffl.android.bot.AdbInputMethod").flattenToShortString() }
                helperCoverage.captureBeforeExit()
                testDeviceControl().stop()
                release.countDown()
                val cancelled = pending.get(10, TimeUnit.SECONDS)
                assertFalse(cancelled.toString(), cancelled.getBoolean("ok"))
                assertEquals(cancelled.toString(), "cancelled", cancelled.getJSONObject("error").getString("code"))
                testDeviceControl().finish(owner)
                assertTrue(success(owner, "status").getBoolean("connected"))
                assertEquals(generation, testAdbConnection().state.value.generation)
                testDeviceControl().resume(owner)
                success(owner, "intent", JSONObject().put("hidden", false).put("component", "${instrumentation.context.packageName}/com.zoffl.android.bot.AdbControlActivity"))
                await { shell("settings get secure default_input_method").trim() == previousIme }
                assertEquals("before Stop", node(0) { it.contentDescription?.toString() == "ADB editor" }?.text?.toString())
                tap(owner, 0, "ADB editor", description = true)
                success(owner, "type", JSONObject().put("value", "after Stop"))
                await { node(0) { it.contentDescription?.toString() == "ADB editor" }?.text?.toString() == "after Stop" }
                assertEquals(previousIme, shell("settings get secure default_input_method").trim())
            } finally {
                release.countDown()
                executor.shutdownNow()
            }
        } finally {
            testDeviceSocketGateway().release(socketRetention)
            testDeviceControl().unregister(owner)
            helperCoverage.disconnect().assertSuccess()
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
        val result = shell("am start -W -f 0x18000000 -n ${instrumentation.context.packageName}/com.zoffl.android.bot.AdbControlActivity --ez cleanup true")
        assertFalse(result, result.contains("Error:"))
        await {
            !Regex("(?:cmp=|mActivityComponent=)${Regex.escape(instrumentation.context.packageName)}/com\\.zoffl\\.android\\.bot\\.AdbControlActivity\\b")
                .containsMatchIn(shell("dumpsys activity activities"))
        }
    }
}
