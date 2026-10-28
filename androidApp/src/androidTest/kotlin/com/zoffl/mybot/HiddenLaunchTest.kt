package com.zoffl.mybot

import org.koin.mp.KoinPlatform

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
import com.zoffl.mybot.device.AdbSetup
import com.zoffl.mybot.device.AdbConnection
import com.zoffl.mybot.device.HiddenApps
import com.zoffl.mybot.schedule.ScheduleTasks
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
import org.junit.Rule
import org.junit.Test

@androidx.test.filters.LargeTest
class HiddenLaunchTest {
    @get:Rule
    val screenCredential = DisposableScreenCredentialRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext
    private val automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
    private val evidence by lazy { File(app.getExternalFilesDir(null), "hidden-launch-proof").apply { mkdirs() } }

    @Test
    fun hiddenControlsPreserveMainScreenAndStopAfterRecentsTakeover() = runBlocking {
        automation.grantRuntimePermission(app.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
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
        KoinPlatform.getKoin().get<ScheduleTasks>()
        DeviceControl.start(coverage?.context ?: app)
        val owner = DeviceControl.register(com.zoffl.mybot.device.DisplayPolicy.PhysicalAllowed)
        val executor = Executors.newSingleThreadExecutor()
        try {
            cleanupFixtures()
            shell("settings delete secure enabled_accessibility_services")
            shell("settings put secure accessibility_enabled 0")
            arguments.getString("pairingPort")?.let { pairingPort ->
                AdbSetup.pair(pairingPort.toInt(), checkNotNull(arguments.getString("pairingCode")))
            }
            if (!restoreConnection) connect(port)
            await { DeviceControl.connected.value }
            app.startActivity(Intent(app, MainActivity::class.java).setAction(MainActivity.OPEN_ADB_SETUP).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            await { displayNode(0) { it.packageName?.toString() == app.packageName && it.text?.toString() == "Android debugging" } != null }
            automation.waitForIdle(300, 5000)
            capture("main-before")
            val savedIme = shell("settings get secure default_device_input_method").trim()
            val mainIme = savedIme.takeUnless { it.isEmpty() || it == "null" }
                ?: shell("settings get secure default_input_method").trim()

            val launched = success(owner, "intent", JSONObject().put("hidden", true)
                .put("component", "${instrumentation.context.packageName}/com.zoffl.mybot.HiddenLaunchActivity"))
            assertTrue(AdbConnection.connected.value)
            coverage?.connected()
            AdbSetup.start(app)
            assertTrue(AdbConnection.connected.value)
            assertTrue(launched.toString(), launched.getBoolean("hidden"))
            val displayId = launched.getInt("displayId")
            val taskId = launched.getInt("taskId")
            val taskLabel = "Hidden launch fixture $taskId"
            assertTrue(displayId > 0)
            assertMainAppVisible()
            await { displayNode(displayId) { it.text?.toString() == taskLabel } != null }
            await { displayNode(displayId) { it.contentDescription?.toString() == "Hidden note" } != null }
            tapHidden(owner, displayId) { it.contentDescription?.toString() == "Hidden note" }
            success(owner, "wait", JSONObject().put("idle", true).put("quietMs", 300))
            for (value in List(4) { listOf("first value", "replacement", "\u4f60\u597d\nSecond line", "", "kept across takeover") }.flatten()) {
                success(owner, "type", JSONObject().put("value", value))
                try {
                    await { displayNode(displayId) { it.contentDescription?.toString() == "Hidden note" }
                        ?.let { it.text?.toString().orEmpty() == value } == true }
                } catch (error: AssertionError) {
                    val observed = displayNode(displayId) { it.contentDescription?.toString() == "Hidden note" }?.text?.toString()
                    throw AssertionError("Expected editor text ${JSONObject.quote(value)}, observed ${JSONObject.quote(observed)}", error)
                }
            }
            success(owner, "wait", JSONObject().put("idle", true).put("quietMs", 200))
            assertMainAppVisible()
            tapHidden(owner, displayId) { it.text?.toString() == "Increment" }
            await { displayNode(displayId) { it.text?.toString() == "Count 1" } != null }
            assertTrue(displayNode(displayId) { it.contentDescription?.toString() == "Hidden note" }?.text?.toString() == "kept across takeover")
            val hiddenScreen = success(owner, "screenshot")
            assertEquals(displayId, hiddenScreen.getInt("displayId"))
            evidence.resolve("hidden-screenshot.json").writeText(hiddenScreen.toString(2))
            assertError("unsupported_action", request(owner, "press", JSONObject().put("action", "home")))
            capture("main-during-hidden")
            assertMainScreenPreserved()
            val savedMainIme = shell("settings get secure default_device_input_method").trim()
            assertEquals(mainIme, savedMainIme.takeUnless { it.isEmpty() || it == "null" }
                ?: shell("settings get secure default_input_method").trim())
            assertMainAppVisible()

            val homePackage = shell("cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME")
                .trim().lineSequence().last().substringBefore('/')
            shell("input -d 0 keyevent KEYCODE_HOME")
            await { displayNode(0) { it.packageName?.toString() == homePackage } != null &&
                displayNode(0) { it.text?.toString() == "Android debugging" } == null }
            capture("home")
            shell("input -d 0 keyevent KEYCODE_APP_SWITCH")
            automation.waitForIdle(300, 5000)
            var card: AccessibilityNodeInfo? = null
            await {
                val panel = displayNode(0) { it.isScrollable && it.viewIdResourceName?.endsWith("/overview_panel") == true }
                card = displayNode(0) { node ->
                    val description = node.contentDescription?.toString()
                    description == taskLabel || description?.endsWith(" $taskLabel") == true
                }
                while (card != null && card?.isClickable != true) card = card?.parent
                val selected = card
                if (panel == null) false else if (selected == null) {
                    assertTrue("Recents must scroll to task $taskId", panel.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD))
                    automation.waitForIdle(200, 5000)
                    false
                } else {
                    val bounds = Rect().also(selected::getBoundsInScreen)
                    val viewport = Rect().also(panel::getBoundsInScreen)
                    if (kotlin.math.abs(bounds.centerX() - viewport.centerX()) <= viewport.width() / 4) true else {
                        val direction = if (bounds.centerX() < viewport.centerX()) AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                            else AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                        assertTrue("Recents must scroll to the fixture card", panel.performAction(direction))
                        automation.waitForIdle(200, 5000)
                        false
                    }
                }
            }
            capture("recents")
            val waitStarted = java.util.concurrent.CountDownLatch(1)
            val waiting = executor.submit<JSONObject> {
                request(owner, "wait", JSONObject().put("idle", true).put("quietMs", 10000), 20_000) { waitStarted.countDown() }
            }
            assertTrue("The hidden wait must be in flight before takeover", waitStarted.await(5, TimeUnit.SECONDS))
            val cardBounds = Rect().also(checkNotNull(card)::getBoundsInScreen)
            shell("input -d 0 tap ${cardBounds.centerX()} ${cardBounds.centerY()}")
            await { displayNode(0) { it.packageName?.toString() == instrumentation.context.packageName && it.text?.toString() == taskLabel } != null }
            await { shell("settings get secure default_input_method").trim() == mainIme }
            assertTrue(displayNode(0) { it.contentDescription?.toString() == "Hidden note" }?.text?.toString() == "kept across takeover")
            assertTrue(displayNode(0) { it.text?.toString() == "Count 1" } != null)
            capture("main-after-takeover")
            assertError("user_takeover", waiting.get(10, TimeUnit.SECONDS))
            assertError("user_takeover", request(owner, "screenshot"))
            assertError("user_takeover", request(owner, "tap", JSONObject()
                .put("screenshotId", hiddenScreen.getString("screenshotId")).put("x", 1).put("y", 1)))
            assertTrue(displayNode(0) { it.text?.toString() == "Count 1" } != null)
            await { app.getSystemService(android.hardware.display.DisplayManager::class.java).getDisplay(displayId) == null }
            val tasks = shell("dumpsys activity activities")
            evidence.resolve("tasks-after-takeover.txt").writeText(tasks)
            assertTrue("The same task must be on display 0", Regex("(?:#| t)$taskId\\b").containsMatchIn(tasks.substringAfter("Display #0").substringBefore("Display #")))
            success(owner, "intent", JSONObject().put("component", "${app.packageName}/com.zoffl.mybot.MainActivity"))
            await { displayNode(0) { it.packageName?.toString() == app.packageName } != null }
            coverage?.capture()
            AdbSetup.disconnect()
            await { !DeviceControl.connected.value }
            assertFalse(app.getSharedPreferences("adb", android.content.Context.MODE_PRIVATE).getBoolean("enabled", false))
            AdbSetup.start(app)
            assertFalse(AdbConnection.connected.value)
            assertError("disconnected", request(owner, "intent", JSONObject().put("hidden", true)
                .put("component", "${instrumentation.context.packageName}/com.zoffl.mybot.HiddenLaunchActivity")))
            assertError("disconnected", request(owner, "screenshot"))
            assertTrue(displayNode(0) { it.packageName?.toString() == app.packageName } != null)
            evidence.resolve("result.json").writeText(JSONObject().put("hiddenDisplayId", displayId)
                .put("taskId", taskId).put("mainScreenPreserved", true).put("statePreserved", true)
                .put("savedConnectionRestored", restoreConnection)
                .put("takeoverStopsControl", true).put("failedHiddenLaunchStaysHidden", true).toString(2))
        } finally {
            DeviceControl.unregister(owner)
            executor.shutdownNow()
            AdbSetup.disconnect()
            AdbSetup.start(app)
            try {
                coverage?.close()
            } finally {
                try {
                    cleanupFixtures()
                } finally {
                    restore("enabled_accessibility_services", previousServices)
                    restore("accessibility_enabled", previousEnabled)
                }
            }
        }
    }

    @Test
    fun hiddenTargetsRemainIsolatedAfterFailedLaunchAndReconnect() = runBlocking {
        val previousServices = shell("settings get secure enabled_accessibility_services").trim()
        val previousEnabled = shell("settings get secure accessibility_enabled").trim()
        DeviceControl.start(app)
        val owner = DeviceControl.register(com.zoffl.mybot.device.DisplayPolicy.PhysicalAllowed)
        val port = (InstrumentationRegistry.getArguments().getString("adbPort") ?: "5555").toInt()
        try {
            cleanupFixtures()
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
            AdbSetup.disconnect()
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
            AdbSetup.disconnect()
            try {
                cleanupFixtures()
            } finally {
                restore("enabled_accessibility_services", previousServices)
                restore("accessibility_enabled", previousEnabled)
            }
        }
    }

    @Test
    fun hiddenDisplayIsReusedAcrossFinishReleaseStopUnregisterAndFailedLaunch() = runBlocking {
        DeviceControl.start(app)
        val owners = List(4) { DeviceControl.register(com.zoffl.mybot.device.DisplayPolicy.VirtualOnly) }
        val physical = DeviceControl.register(com.zoffl.mybot.device.DisplayPolicy.PhysicalAllowed)
        val args = JSONObject().put("component", "${instrumentation.context.packageName}/com.zoffl.mybot.HiddenLaunchActivity")
        val port = (InstrumentationRegistry.getArguments().getString("adbPort") ?: "5555").toInt()
        try {
            cleanupFixtures()
            connect(port)
            await { DeviceControl.connected.value }
            val first = success(owners[0], "intent", args)
            val displayId = first.getInt("displayId")
            val oldFrame = success(owners[0], "screenshot")
            assertError("busy", request(owners[1], "intent", args))
            DeviceControl.finish(owners[0]).join()
            assertEquals(displayId, success(owners[1], "intent", args).getInt("displayId"))
            val fresh = success(owners[1], "screenshot")
            assertFalse(oldFrame.getString("screenshotId") == fresh.getString("screenshotId"))
            assertError("stale_screenshot", request(owners[1], "tap", JSONObject()
                .put("screenshotId", oldFrame.getString("screenshotId")).put("x", 1).put("y", 1)))
            success(owners[1], "release")
            assertError("hidden_target_required", request(owners[0], "screenshot"))
            assertEquals(displayId, success(owners[0], "intent", args).getInt("displayId"))
            DeviceControl.stop()
            assertError("stopped", request(owners[0], "screenshot"))
            assertEquals(displayId, success(owners[2], "intent", args).getInt("displayId"))
            DeviceControl.unregister(owners[2])
            assertEquals(displayId, success(owners[3], "intent", args).getInt("displayId"))
            assertError("hidden_launch_failed", request(owners[3], "intent", JSONObject()
                .put("component", "${app.packageName}/com.zoffl.mybot.MissingActivity")))
            assertError("hidden_launch_failed", request(owners[3], "screenshot"))
            DeviceControl.finish(owners[3]).join()
            val physicalHidden = HiddenApps.launch(physical, kotlinx.serialization.json.buildJsonObject {
                put("component", kotlinx.serialization.json.JsonPrimitive(args.getString("component")))
            })
            assertEquals(displayId, physicalHidden["displayId"]!!.toString().toInt())
            HiddenApps.release(physical)
            assertEquals(0, HiddenApps.display(physical))
            DeviceControl.finish(physical).join()
            AdbSetup.disconnect()
            await { !DeviceControl.connected.value }
            connect(port)
            await { DeviceControl.connected.value }
            assertError("hidden_target_required", request(owners[1], "screenshot"))
            val replacement = success(owners[1], "intent", args).getInt("displayId")
            assertTrue(replacement > 0)
            assertTrue(replacement != displayId)
        } finally {
            (owners + physical).forEach { DeviceControl.unregister(it) }
            AdbSetup.disconnect()
            cleanupFixtures()
        }
    }

    @Test
    fun leasedDisplaysSurviveSixtySecondsAndIdleDisplaysExpireWithTasks() = runBlocking {
        DeviceControl.start(app)
        val owner = DeviceControl.register(com.zoffl.mybot.device.DisplayPolicy.VirtualOnly)
        val next = DeviceControl.register(com.zoffl.mybot.device.DisplayPolicy.VirtualOnly)
        val args = JSONObject().put("component", "${instrumentation.context.packageName}/com.zoffl.mybot.HiddenLaunchActivity")
        val manager = app.getSystemService(android.hardware.display.DisplayManager::class.java)
        val port = (InstrumentationRegistry.getArguments().getString("adbPort") ?: "5555").toInt()
        try {
            cleanupFixtures()
            connect(port)
            await { DeviceControl.connected.value }
            val displayId = success(owner, "intent", args).getInt("displayId")
            delay(60_100)
            assertEquals(displayId, success(owner, "screenshot").getInt("displayId"))
            DeviceControl.finish(owner).join()
            assertEquals(displayId, success(next, "intent", args).getInt("displayId"))
            delay(60_100)
            assertEquals(displayId, success(next, "screenshot").getInt("displayId"))
            val releasedAt = SystemClock.elapsedRealtime()
            DeviceControl.finish(next).join()
            delay(59_000)
            assertTrue(manager.getDisplay(displayId) != null)
            assertTrue(shell("dumpsys activity activities").substringAfter("Display #$displayId").substringBefore("Display #")
                .contains("HiddenLaunchActivity"))
            await { manager.getDisplay(displayId) == null }
            assertTrue(SystemClock.elapsedRealtime() - releasedAt >= 60_000)
        } finally {
            DeviceControl.unregister(owner)
            DeviceControl.unregister(next)
            AdbSetup.disconnect()
            cleanupFixtures()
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
        val connection = async(Dispatchers.IO) { AdbSetup.connect(port) }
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
            AdbSetup.connect(port)
        }
    }

    private fun find(node: AccessibilityNodeInfo?, predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (node == null) return null
        if (predicate(node)) return node
        for (index in 0 until node.childCount) find(node.getChild(index), predicate)?.let { return it }
        return null
    }

    private fun displayNode(displayId: Int, predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? =
        automation.windowsOnAllDisplays[displayId].orEmpty().asSequence()
            .mapNotNull { find(it.root, predicate) }.firstOrNull()

    private fun tapHidden(owner: String, displayId: Int, predicate: (AccessibilityNodeInfo) -> Boolean) {
        val node = checkNotNull(displayNode(displayId, predicate))
        val bounds = Rect().also(node::getBoundsInScreen)
        val image = success(owner, "screenshot")
        success(owner, "tap", JSONObject().put("screenshotId", image.getString("screenshotId"))
            .put("x", bounds.exactCenterX() / image.getDouble("scaleX"))
            .put("y", bounds.exactCenterY() / image.getDouble("scaleY")))
    }

    private fun assertMainAppVisible() {
        assertTrue("MyBot must remain visible on display 0", displayNode(0) {
            it.packageName?.toString() == app.packageName && it.text?.toString() == "Android debugging"
        } != null)
    }

    private fun cleanupFixtures() {
        val result = shell("am start -W -f 0x18000000 -n ${instrumentation.context.packageName}/com.zoffl.mybot.HiddenLaunchActivity --ez cleanup true")
        assertFalse(result, result.contains("Error:"))
        await { !Regex("(?:cmp=|mActivityComponent=)${Regex.escape(instrumentation.context.packageName)}/com\\.zoffl\\.mybot\\.HiddenLaunchActivity\\b")
            .containsMatchIn(shell("dumpsys activity activities")) }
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
        val settle = name == "main-before" || name == "main-during-hidden" || name == "home" || name == "recents"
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

    private fun request(owner: String, command: String, args: JSONObject = JSONObject(), timeoutMs: Long = 10_000, onSent: (() -> Unit)? = null): JSONObject = LocalSocket().use { socket ->
        socket.connect(LocalSocketAddress(File(app.filesDir, "device-control/control.sock").absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
        socket.soTimeout = (timeoutMs + 5_000).toInt()
        val payload = JSONObject().put("id", UUID.randomUUID().toString()).put("owner", owner)
            .put("command", command).put("args", args).put("timeoutMs", timeoutMs)
        socket.outputStream.write((payload.toString() + "\n").toByteArray())
        socket.outputStream.flush()
        onSent?.invoke()
        JSONObject(socket.inputStream.bufferedReader().readLine())
    }
}
