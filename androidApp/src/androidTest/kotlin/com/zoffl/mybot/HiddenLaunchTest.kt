package com.zoffl.mybot

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.UiAutomation
import android.content.Intent
import android.graphics.Rect
import android.graphics.BitmapFactory
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.device.DeviceControl
import com.zoffl.mybot.device.HiddenApps
import com.zoffl.mybot.schedule.ScheduleTasks
import com.zoffl.mybot.ui.adb.AdbSetupActivity
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.delay
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HiddenLaunchTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext
    private val automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
    private val evidence by lazy { File(app.getExternalFilesDir(null), "hidden-launch-proof").apply { mkdirs() } }

    @Test
    fun hiddenControlsPreserveMainScreenAndStopAfterRecentsTakeover() = runBlocking {
        automation.serviceInfo = automation.serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        val previousServices = shell("settings get secure enabled_accessibility_services").trim()
        val previousEnabled = shell("settings get secure accessibility_enabled").trim()
        val arguments = InstrumentationRegistry.getArguments()
        val port = (arguments.getString("adbPort") ?: "5555").toInt()
        val restoreConnection = arguments.getString("restoreConnection") == "true"
        if (restoreConnection) app.getSharedPreferences("adb", android.content.Context.MODE_PRIVATE)
            .edit().putBoolean("enabled", true).commit()
        val coverage = HiddenServerCoverage.create(app, automation)
        ScheduleTasks.get(app)
        DeviceControl.start(coverage?.context ?: app)
        val owner = DeviceControl.register()
        val executor = Executors.newSingleThreadExecutor()
        try {
            shell("settings delete secure enabled_accessibility_services")
            shell("settings put secure accessibility_enabled 0")
            arguments.getString("pairingPort")?.let { pairingPort ->
                HiddenApps.pair(pairingPort.toInt(), checkNotNull(arguments.getString("pairingCode")))
            }
            if (!restoreConnection) connect(port)
            await { DeviceControl.connected.value }
            app.startActivity(Intent(app, AdbSetupActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            await { find(automation.rootInActiveWindow) { it.text?.toString() == "Android debugging" } != null }
            automation.waitForIdle(300, 5000)
            capture("main-before")
            val savedIme = shell("settings get secure default_device_input_method").trim()
            val mainIme = savedIme.takeUnless { it.isEmpty() || it == "null" }
                ?: shell("settings get secure default_input_method").trim()

            val launched = success(owner, "intent", JSONObject().put("hidden", true)
                .put("component", "${instrumentation.context.packageName}/com.zoffl.mybot.HiddenLaunchActivity"))
            assertTrue(HiddenApps.connected.value)
            coverage?.connected()
            HiddenApps.start(app)
            assertTrue(HiddenApps.connected.value)
            assertTrue(launched.toString(), launched.getBoolean("hidden"))
            val displayId = launched.getInt("displayId")
            val taskId = launched.getInt("taskId")
            assertTrue(displayId > 0)
            await { automation.rootInActiveWindow?.packageName?.toString() == app.packageName }
            await { hiddenNode(displayId) { it.contentDescription?.toString() == "Hidden note" } != null }
            tapHidden(owner, displayId) { it.contentDescription?.toString() == "Hidden note" }
            success(owner, "type", JSONObject().put("value", "kept across takeover"))
            await { hiddenNode(displayId) { it.text?.toString() == "kept across takeover" } != null }
            success(owner, "wait", JSONObject().put("idle", true).put("quietMs", 200))
            assertEquals(app.packageName, automation.rootInActiveWindow?.packageName?.toString())
            tapHidden(owner, displayId) { it.text?.toString() == "Increment" }
            await { hiddenNode(displayId) { it.text?.toString() == "Count 1" } != null }
            assertTrue(hiddenNode(displayId) { it.text?.toString() == "kept across takeover" } != null)
            val hiddenScreen = success(owner, "screenshot")
            assertEquals(displayId, hiddenScreen.getInt("displayId"))
            evidence.resolve("hidden-screenshot.json").writeText(hiddenScreen.toString(2))
            assertError("unsupported_action", request(owner, "press", JSONObject().put("action", "home")))
            capture("main-during-hidden")
            assertMainScreenPreserved()
            val savedMainIme = shell("settings get secure default_device_input_method").trim()
            assertEquals(mainIme, savedMainIme.takeUnless { it.isEmpty() || it == "null" }
                ?: shell("settings get secure default_input_method").trim())
            assertEquals(app.packageName, automation.rootInActiveWindow?.packageName?.toString())

            val waiting = executor.submit<JSONObject> {
                request(owner, "wait", JSONObject().put("idle", true).put("quietMs", 10000), 20_000)
            }
            shell("input -d 0 keyevent KEYCODE_APP_SWITCH")
            var card: AccessibilityNodeInfo? = null
            await {
                card = find(automation.rootInActiveWindow) { node ->
                    node.contentDescription?.toString()?.endsWith("Hidden launch fixture") == true && node.viewIdResourceName?.endsWith("/snapshot") == true
                }
                card != null
            }
            capture("recents")
            var selected = card
            while (selected != null && !selected.isClickable) selected = selected.parent
            assertTrue("The native app card must be clickable", selected?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true)
            await { automation.rootInActiveWindow?.packageName?.toString() == instrumentation.context.packageName }
            await { shell("settings get secure default_input_method").trim() == mainIme }
            val mainTree = automation.rootInActiveWindow
            assertTrue(find(mainTree) { it.text?.toString() == "kept across takeover" } != null)
            assertTrue(find(mainTree) { it.text?.toString() == "Count 1" } != null)
            capture("main-after-takeover")
            assertError("user_takeover", waiting.get(10, TimeUnit.SECONDS))
            assertError("user_takeover", request(owner, "screenshot"))
            assertError("user_takeover", request(owner, "tap", JSONObject()
                .put("screenshotId", hiddenScreen.getString("screenshotId")).put("x", 1).put("y", 1)))
            assertTrue(find(automation.rootInActiveWindow) { it.text?.toString() == "Count 1" } != null)
            await { app.getSystemService(android.hardware.display.DisplayManager::class.java).getDisplay(displayId) == null }
            val tasks = shell("dumpsys activity activities")
            evidence.resolve("tasks-after-takeover.txt").writeText(tasks)
            assertTrue("The same task must be on display 0", tasks.substringAfter("Display #0").substringBefore("Display #").contains("#$taskId"))
            success(owner, "intent", JSONObject().put("component", "${app.packageName}/com.zoffl.mybot.MainActivity"))
            await { automation.rootInActiveWindow?.packageName?.toString() == app.packageName }
            coverage?.capture()
            HiddenApps.disconnect()
            await { !DeviceControl.connected.value }
            assertFalse(app.getSharedPreferences("adb", android.content.Context.MODE_PRIVATE).getBoolean("enabled", false))
            HiddenApps.start(app)
            assertFalse(HiddenApps.connected.value)
            assertError("disconnected", request(owner, "intent", JSONObject().put("hidden", true)
                .put("component", "${instrumentation.context.packageName}/com.zoffl.mybot.HiddenLaunchActivity")))
            assertError("disconnected", request(owner, "screenshot"))
            assertEquals(app.packageName, automation.rootInActiveWindow?.packageName?.toString())
            evidence.resolve("result.json").writeText(JSONObject().put("hiddenDisplayId", displayId)
                .put("taskId", taskId).put("mainScreenPreserved", true).put("statePreserved", true)
                .put("savedConnectionRestored", restoreConnection)
                .put("takeoverStopsControl", true).put("failedHiddenLaunchStaysHidden", true).toString(2))
        } finally {
            DeviceControl.unregister(owner)
            executor.shutdownNow()
            HiddenApps.disconnect()
            HiddenApps.start(app)
            try {
                coverage?.close()
            } finally {
                restore("enabled_accessibility_services", previousServices)
                restore("accessibility_enabled", previousEnabled)
            }
        }
    }

    @Test
    fun hiddenTargetsRemainIsolatedAfterFailedLaunchAndReconnect() = runBlocking {
        val previousServices = shell("settings get secure enabled_accessibility_services").trim()
        val previousEnabled = shell("settings get secure accessibility_enabled").trim()
        DeviceControl.start(app)
        val owner = DeviceControl.register()
        val port = (InstrumentationRegistry.getArguments().getString("adbPort") ?: "5555").toInt()
        try {
            shell("settings delete secure enabled_accessibility_services")
            shell("settings put secure accessibility_enabled 0")
            connect(port)
            await { DeviceControl.connected.value }
            assertError("hidden_launch_failed", request(owner, "intent", JSONObject().put("hidden", true)
                .put("component", "${app.packageName}/com.zoffl.mybot.MissingActivity")))
            assertError("hidden_launch_failed", request(owner, "screenshot"))
            success(owner, "release")
            assertEquals(0, success(owner, "screenshot").getInt("displayId"))
            val args = JSONObject().put("hidden", true)
                .put("component", "${instrumentation.context.packageName}/com.zoffl.mybot.HiddenLaunchActivity")
            val launched = success(owner, "intent", args)
            val associations = shell("cmd companiondevice list 0")
            val frame = success(owner, "screenshot")
            assertEquals(launched.getInt("displayId"), frame.getInt("displayId"))
            val relaunched = success(owner, "intent", args)
            assertEquals(frame.getInt("displayId"), relaunched.getInt("displayId"))
            assertEquals(frame.getInt("displayId"), success(owner, "screenshot").getInt("displayId"))
            assertError("intent_failed", request(owner, "intent", JSONObject()
                .put("component", "${app.packageName}/com.zoffl.mybot.MissingActivity")))
            assertEquals(frame.getInt("displayId"), success(owner, "screenshot").getInt("displayId"))
            HiddenApps.disconnect()
            await { !DeviceControl.connected.value }
            connect(port)
            await { DeviceControl.connected.value }
            assertError("adb_disconnected", request(owner, "screenshot"))
            assertError("adb_disconnected", request(owner, "type", JSONObject().put("value", "must stay hidden")))
            assertTrue(success(owner, "intent", args).getInt("displayId") > 0)
            assertEquals(associations, shell("cmd companiondevice list 0"))
            assertTrue(success(owner, "screenshot").getInt("displayId") > 0)
        } finally {
            DeviceControl.unregister(owner)
            HiddenApps.disconnect()
            restore("enabled_accessibility_services", previousServices)
            restore("accessibility_enabled", previousEnabled)
        }
    }

    private fun await(predicate: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 15_000
        while (!predicate()) {
            assertTrue("Timed out waiting for Android state", SystemClock.uptimeMillis() < deadline)
            SystemClock.sleep(100)
        }
    }

    private suspend fun connect(port: Int) = supervisorScope {
        var authorized = false
        val connection = async(Dispatchers.IO) { HiddenApps.connect(port) }
        while (!connection.isCompleted) {
            val root = automation.rootInActiveWindow
            if (root?.packageName?.toString() == "com.android.systemui" &&
                find(root) { it.text?.toString() == "Allow USB debugging?" } != null) {
                val allow = find(root) { it.text?.toString() == "Allow" && it.isClickable }
                if (allow?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) authorized = true
            }
            delay(100)
        }
        try {
            connection.await()
        } catch (error: Exception) {
            if (!authorized) throw error
            HiddenApps.connect(port)
        }
    }

    private fun find(node: AccessibilityNodeInfo?, predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (node == null) return null
        if (predicate(node)) return node
        for (index in 0 until node.childCount) find(node.getChild(index), predicate)?.let { return it }
        return null
    }

    private fun hiddenNode(displayId: Int, predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? =
        automation.windowsOnAllDisplays[displayId].orEmpty().asSequence()
            .mapNotNull { find(it.root, predicate) }.firstOrNull()

    private fun tapHidden(owner: String, displayId: Int, predicate: (AccessibilityNodeInfo) -> Boolean) {
        val node = checkNotNull(hiddenNode(displayId, predicate))
        val bounds = Rect().also(node::getBoundsInScreen)
        val image = success(owner, "screenshot")
        success(owner, "tap", JSONObject().put("screenshotId", image.getString("screenshotId"))
            .put("x", bounds.exactCenterX() / image.getDouble("scaleX"))
            .put("y", bounds.exactCenterY() / image.getDouble("scaleY")))
    }

    private fun assertMainScreenPreserved() {
        val before = BitmapFactory.decodeFile(evidence.resolve("main-before.png").absolutePath)
        val after = BitmapFactory.decodeFile(evidence.resolve("main-during-hidden.png").absolutePath)
        try {
            assertEquals(before.width, after.width)
            assertEquals(before.height, after.height)
            val top = before.height / 8
            val height = before.height * 3 / 4
            val expected = IntArray(before.width * height)
            val actual = IntArray(expected.size)
            before.getPixels(expected, 0, before.width, 0, top, before.width, height)
            after.getPixels(actual, 0, after.width, 0, top, after.width, height)
            assertTrue("Hidden controls changed the main screen", expected.indices.count { expected[it] != actual[it] } <= expected.size / 1000)
        } finally {
            before.recycle()
            after.recycle()
        }
    }

    private fun capture(name: String) {
        var bitmap = checkNotNull(automation.takeScreenshot())
        val deadline = SystemClock.uptimeMillis() + 5000
        val settle = name == "main-before" || name == "main-during-hidden"
        var stable = 0
        while (settle && stable < 3 && SystemClock.uptimeMillis() < deadline) {
            Thread.sleep(200)
            val next = checkNotNull(automation.takeScreenshot())
            stable = if (bitmap.sameAs(next)) stable + 1 else 0
            bitmap.recycle()
            bitmap = next
        }
        try {
            if (settle) assertEquals("The screenshot did not settle", 3, stable)
            evidence.resolve("$name.png").outputStream().use {
                assertTrue(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally { bitmap.recycle() }
    }

    private fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
        automation.executeShellCommand(command)
    ).bufferedReader().use { it.readText() }

    private fun restore(key: String, value: String) {
        shell(if (value.isEmpty() || value == "null") "settings delete secure $key" else "settings put secure $key $value")
    }

    private fun success(owner: String, command: String, args: JSONObject = JSONObject()): JSONObject {
        val response = request(owner, command, args)
        assertTrue(response.toString(), response.getBoolean("ok"))
        return response.getJSONObject("result")
    }

    private fun assertError(code: String, response: JSONObject) {
        assertFalse(response.toString(), response.getBoolean("ok"))
        assertEquals(response.toString(), code, response.getJSONObject("error").getString("code"))
    }

    private fun request(owner: String, command: String, args: JSONObject = JSONObject(), timeoutMs: Long = 10_000): JSONObject = LocalSocket().use { socket ->
        socket.connect(LocalSocketAddress(File(app.filesDir, "device-control/control.sock").absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
        socket.soTimeout = (timeoutMs + 5_000).toInt()
        val payload = JSONObject().put("id", UUID.randomUUID().toString()).put("owner", owner)
            .put("command", command).put("args", args).put("timeoutMs", timeoutMs)
        socket.outputStream.write((payload.toString() + "\n").toByteArray())
        socket.outputStream.flush()
        JSONObject(socket.inputStream.bufferedReader().readLine())
    }
}
