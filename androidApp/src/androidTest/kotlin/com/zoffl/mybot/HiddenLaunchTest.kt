package com.zoffl.mybot

import android.app.UiAutomation
import android.content.Intent
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.device.DeviceControl
import com.zoffl.mybot.device.HiddenApps
import com.zoffl.mybot.ui.adb.AdbSetupActivity
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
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
        val previousServices = shell("settings get secure enabled_accessibility_services").trim()
        val previousEnabled = shell("settings get secure accessibility_enabled").trim()
        val arguments = InstrumentationRegistry.getArguments()
        val port = (arguments.getString("adbPort") ?: "5555").toInt()
        val restoreConnection = arguments.getString("restoreConnection") == "true"
        if (restoreConnection) app.getSharedPreferences("adb", android.content.Context.MODE_PRIVATE)
            .edit().putInt("port", port).commit()
        DeviceControl.start(app)
        val owner = DeviceControl.register()
        val executor = Executors.newSingleThreadExecutor()
        try {
            val component = "${app.packageName}/com.zoffl.mybot.device.DeviceAccessibilityService"
            val services = previousServices.takeUnless { it == "null" }.orEmpty().split(':')
                .filter { it.isNotBlank() }.plus(component).distinct().joinToString(":")
            restore("enabled_accessibility_services", services.split(':').filter { it != component }.joinToString(":"))
            shell("settings put secure enabled_accessibility_services $services")
            shell("settings put secure accessibility_enabled 1")
            await { DeviceControl.connected.value }
            arguments.getString("pairingPort")?.let { pairingPort ->
                HiddenApps.pair(pairingPort.toInt(), checkNotNull(arguments.getString("pairingCode")))
            }
            if (!restoreConnection) HiddenApps.connect(port)
            app.startActivity(Intent(app, AdbSetupActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            await { automation.rootInActiveWindow?.packageName?.toString() == app.packageName }
            capture("main-before")

            val launched = success(owner, "intent", JSONObject().put("hidden", true)
                .put("component", "${instrumentation.context.packageName}/com.zoffl.mybot.HiddenLaunchActivity"))
            assertTrue(HiddenApps.connected.value)
            HiddenApps.start(app)
            assertTrue(HiddenApps.connected.value)
            assertTrue(launched.toString(), launched.getBoolean("hidden"))
            val displayId = launched.getInt("displayId")
            val taskId = launched.getInt("taskId")
            assertTrue(displayId > 0)
            assertEquals(app.packageName, automation.rootInActiveWindow?.packageName?.toString())
            await { request(owner, "screen").optJSONObject("result")?.toString()?.contains("Hidden launch fixture") == true }
            success(owner, "type", JSONObject().put("description", "Hidden note").put("value", "kept across takeover"))
            success(owner, "wait", JSONObject().put("text", "kept across takeover"))
            success(owner, "click", JSONObject().put("description", "Hidden note"))
            success(owner, "wait", JSONObject().put("idle", true).put("quietMs", 200))
            assertEquals(app.packageName, automation.rootInActiveWindow?.packageName?.toString())
            success(owner, "click", JSONObject().put("text", "Increment"))
            success(owner, "wait", JSONObject().put("text", "Count 1"))
            val hiddenScreen = success(owner, "screen")
            assertTrue(hiddenScreen.toString(), hiddenScreen.toString().contains("kept across takeover"))
            assertTrue(hiddenScreen.toString(), hiddenScreen.toString().contains("Count 1"))
            evidence.resolve("hidden-screen.json").writeText(hiddenScreen.toString(2))
            success(owner, "screenshot").also { evidence.resolve("hidden-screenshot.json").writeText(it.toString(2)) }
            assertError("unsupported_action", request(owner, "press", JSONObject().put("action", "home")))
            capture("main-during-hidden")
            assertEquals(app.packageName, automation.rootInActiveWindow?.packageName?.toString())

            val waiting = executor.submit<JSONObject> {
                request(owner, "wait", JSONObject().put("text", "Never appears on the fixture"), 20_000)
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
            val mainTree = automation.rootInActiveWindow
            assertTrue(find(mainTree) { it.text?.toString() == "kept across takeover" } != null)
            assertTrue(find(mainTree) { it.text?.toString() == "Count 1" } != null)
            capture("main-after-takeover")
            assertError("user_takeover", waiting.get(10, TimeUnit.SECONDS))
            assertError("user_takeover", request(owner, "screen"))
            assertError("user_takeover", request(owner, "click", JSONObject().put("text", "Increment")))
            assertTrue(find(automation.rootInActiveWindow) { it.text?.toString() == "Count 1" } != null)
            await { app.getSystemService(android.hardware.display.DisplayManager::class.java).getDisplay(displayId) == null }
            val tasks = shell("dumpsys activity activities")
            evidence.resolve("tasks-after-takeover.txt").writeText(tasks)
            assertTrue("The same task must be on display 0", tasks.substringAfter("Display #0").substringBefore("Display #").contains("#$taskId"))
            success(owner, "intent", JSONObject().put("component", "${app.packageName}/com.zoffl.mybot.ui.adb.AdbSetupActivity"))
            await { automation.rootInActiveWindow?.packageName?.toString() == app.packageName }
            HiddenApps.disconnect()
            assertFalse(app.getSharedPreferences("adb", android.content.Context.MODE_PRIVATE).contains("port"))
            HiddenApps.start(app)
            assertFalse(HiddenApps.connected.value)
            assertError("adb_disconnected", request(owner, "intent", JSONObject().put("hidden", true)
                .put("component", "${instrumentation.context.packageName}/com.zoffl.mybot.HiddenLaunchActivity")))
            assertError("adb_disconnected", request(owner, "screen"))
            assertEquals(app.packageName, automation.rootInActiveWindow?.packageName?.toString())
            evidence.resolve("result.json").writeText(JSONObject().put("hiddenDisplayId", displayId)
                .put("taskId", taskId).put("mainScreenPreserved", true).put("statePreserved", true)
                .put("savedConnectionRestored", restoreConnection)
                .put("takeoverStopsControl", true).put("failedHiddenLaunchStaysHidden", true).toString(2))
        } finally {
            DeviceControl.unregister(owner)
            executor.shutdownNow()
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

    private fun find(node: AccessibilityNodeInfo?, predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (node == null) return null
        if (predicate(node)) return node
        for (index in 0 until node.childCount) find(node.getChild(index), predicate)?.let { return it }
        return null
    }

    private fun capture(name: String) {
        automation.takeScreenshot()?.let { bitmap ->
            evidence.resolve("$name.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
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
