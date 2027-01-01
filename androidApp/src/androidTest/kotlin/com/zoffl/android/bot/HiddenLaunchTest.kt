package com.zoffl.android.bot

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import androidx.test.filters.LargeTest
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.android.bot.gateway.device.AdbPairingClient
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.gateway.device.IntentLaunchSpec
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.device.AdbConnectionState
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.stateful.schedule.ScheduleTasks
import com.zoffl.android.bot.util.Result
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.koin.mp.KoinPlatform

@LargeTest
class HiddenLaunchTest {
    @get:Rule(order = 1)
    val helperCoverage = HiddenHelperCoverageRule()

    @get:Rule(order = 0)
    val screenCredential = DisposableScreenCredentialRule()

    private val harness = HiddenLaunchHarness(helperCoverage)

    @Test
    fun requestedHiddenTaskStaysVisibleAcrossAppSwitchesAndInput() = runBlocking {
        harness.automation.serviceInfo = harness.automation.serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        val socketRetention = testDeviceSocketGateway().retain().assertSuccess()
        val owner = testDeviceControl().register(DisplayPolicy.VirtualOnly)
        val port = (InstrumentationRegistry.getArguments().getString("adbPort") ?: "5555").toInt()
        val firstApp = JSONObject().put("component", "${harness.instrumentation.context.packageName}/com.zoffl.android.bot.HiddenLaunchActivity")
        val secondApp = JSONObject().put("component", "${harness.instrumentation.context.packageName}/com.zoffl.android.bot.AdbControlActivity")
        try {
            harness.cleanupFixtures()
            harness.connect(port).assertSuccess()
            harness.await { testDeviceControl().state.value is Readiness.Ready }
            val first = harness.success(owner, "intent", firstApp)
            val displayId = first.getInt("displayId")
            harness.success(owner, "wait", JSONObject().put("idle", true).put("quietMs", 300))
            harness.await { harness.displayNode(displayId) { it.contentDescription?.toString() == "Hidden note" } != null }

            val second = harness.success(owner, "intent", secondApp)
            assertEquals(displayId, second.getInt("displayId"))
            assertTrue(first.getInt("taskId") != second.getInt("taskId"))
            harness.success(owner, "wait", JSONObject().put("idle", true).put("quietMs", 300))
            harness.await { harness.displayNode(displayId) { it.contentDescription?.toString() == "ADB editor" } != null }
            harness.tapHidden(owner, displayId) { it.contentDescription?.toString() == "ADB editor" }
            harness.await { harness.displayNode(displayId) { it.contentDescription?.toString() == "ADB editor" }?.isFocused == true }
            harness.withoutAutomation(displayId) { harness.success(owner, "type", JSONObject().put("value", "selected app")) }
            harness.await { harness.displayNode(displayId) { it.contentDescription?.toString() == "ADB editor" }?.text?.toString() == "selected app" }
            harness.withoutAutomation(displayId) { harness.success(owner, "editor-action") }
            harness.await { harness.displayNode(displayId) { it.text?.toString() == "Editor action ${EditorInfo.IME_ACTION_UNSPECIFIED}" } != null }

            val returned = harness.success(owner, "intent", firstApp)
            assertEquals(first.getInt("taskId"), returned.getInt("taskId"))
            harness.success(owner, "wait", JSONObject().put("idle", true).put("quietMs", 300))
            harness.await { harness.displayNode(displayId) { it.contentDescription?.toString() == "Hidden note" } != null }
            harness.tapHidden(owner, displayId) { it.contentDescription?.toString() == "Hidden note" }
            harness.await { harness.displayNode(displayId) { it.contentDescription?.toString() == "Hidden note" }?.isFocused == true }
            harness.withoutAutomation(displayId) { harness.success(owner, "type", JSONObject().put("value", "returned app")) }
            harness.await { harness.displayNode(displayId) { it.contentDescription?.toString() == "Hidden note" }?.text?.toString() == "returned app" }

            assertEquals(second.getInt("taskId"), harness.success(owner, "intent", secondApp).getInt("taskId"))
            harness.success(owner, "wait", JSONObject().put("idle", true).put("quietMs", 300))
            harness.await { harness.displayNode(displayId) { it.contentDescription?.toString() == "ADB editor" } != null }
        } finally {
            testDeviceSocketGateway().release(socketRetention)
            testDeviceControl().unregister(owner)
            helperCoverage.disconnect().assertSuccess()
            harness.cleanupFixtures()
            val cleaned = harness.shell("am start -W -f 0x18000000 -n ${harness.instrumentation.context.packageName}/com.zoffl.android.bot.AdbControlActivity --ez cleanup true")
            assertFalse(cleaned, cleaned.contains("Error:"))
        }
    }

    @Test
    fun hiddenControlsPreserveMainScreenAndStopAfterRecentsTakeover() = runBlocking {
        harness.automation.grantRuntimePermission(harness.app.packageName, Manifest.permission.POST_NOTIFICATIONS)
        harness.automation.serviceInfo = harness.automation.serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        val previousServices = harness.shell("settings get secure enabled_accessibility_services").trim()
        val previousEnabled = harness.shell("settings get secure accessibility_enabled").trim()
        val arguments = InstrumentationRegistry.getArguments()
        val port = (arguments.getString("adbPort") ?: "5555").toInt()
        val restoreConnection = arguments.getString("restoreConnection") == "true"
        if (restoreConnection) harness.app.getSharedPreferences("adb", Context.MODE_PRIVATE)
            .edit().putBoolean("enabled", true).commit()
        KoinPlatform.getKoin().get<ScheduleTasks>()
        val socketRetention = testDeviceSocketGateway().retain().assertSuccess()
        val owner = testDeviceControl().register(DisplayPolicy.PhysicalAllowed)
        val executor = Executors.newSingleThreadExecutor()
        try {
            harness.cleanupFixtures()
            harness.shell("settings delete secure enabled_accessibility_services")
            harness.shell("settings put secure accessibility_enabled 0")
            arguments.getString("pairingPort")?.let { pairingPort ->
                KoinPlatform.getKoin().get<AdbPairingClient>().pair(pairingPort.toInt(), checkNotNull(arguments.getString("pairingCode"))).assertSuccess()
            }
            if (!restoreConnection) harness.connect(port).assertSuccess()
            harness.await { testDeviceControl().state.value is Readiness.Ready }
            harness.app.startActivity(Intent(harness.app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            harness.await { harness.displayNode(0) { it.contentDescription?.toString() == "Settings" }
                ?.let(harness::clickableAncestor)?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true }
            harness.await { harness.displayNode(0) { it.text?.toString() == "Device control" }
                ?.let(harness::clickableAncestor)?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true }
            harness.await { harness.displayNode(0) { it.text?.toString() == "Android debugging" }
                ?.let(harness::clickableAncestor)?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true }
            harness.await { harness.displayNode(0) { it.packageName?.toString() == harness.app.packageName && it.text?.toString() == "Android debugging" } != null }
            harness.automation.waitForIdle(300, 5000)
            harness.capture("main-before")
            val savedIme = harness.shell("settings get secure default_device_input_method").trim()
            val mainIme = savedIme.takeUnless { it.isEmpty() || it == "null" }
                ?: harness.shell("settings get secure default_input_method").trim()

            val launched = harness.success(owner, "intent", JSONObject().put("hidden", true)
                .put("component", "${harness.instrumentation.context.packageName}/com.zoffl.android.bot.HiddenLaunchActivity"))
            assertTrue(testAdbConnection().state.value is AdbConnectionState.Connected)
            helperCoverage.attachAfterReconnect()
            testAdbSetup().start()
            assertTrue(testAdbConnection().state.value is AdbConnectionState.Connected)
            assertTrue(launched.toString(), launched.getBoolean("hidden"))
            val displayId = launched.getInt("displayId")
            val taskId = launched.getInt("taskId")
            val taskLabel = "Hidden launch fixture $taskId"
            assertTrue(displayId > 0)
            harness.assertMainAppVisible()
            harness.await { harness.displayNode(displayId) { it.text?.toString() == taskLabel } != null }
            harness.await { harness.displayNode(displayId) { it.contentDescription?.toString() == "Hidden note" } != null }
            harness.tapHidden(owner, displayId) { it.contentDescription?.toString() == "Hidden note" }
            harness.await { harness.displayNode(displayId) { it.contentDescription?.toString() == "Hidden note" }?.isFocused == true }
            harness.success(owner, "wait", JSONObject().put("idle", true).put("quietMs", 300))
            for (value in List(4) { listOf("first value", "replacement", "\u4f60\u597d\nSecond line", "", "kept across takeover") }.flatten()) {
                harness.withoutAutomation(displayId) { harness.success(owner, "type", JSONObject().put("value", value)) }
                try {
                    harness.await { harness.displayNode(displayId) { it.contentDescription?.toString() == "Hidden note" }
                        ?.let { it.text?.toString().orEmpty() == value } == true }
                } catch (error: AssertionError) {
                    val observed = harness.displayNode(displayId) { it.contentDescription?.toString() == "Hidden note" }?.text?.toString()
                    throw AssertionError("Expected editor text ${JSONObject.quote(value)}, observed ${JSONObject.quote(observed)}", error)
                }
            }
            harness.success(owner, "wait", JSONObject().put("idle", true).put("quietMs", 200))
            harness.assertMainAppVisible()
            harness.tapHidden(owner, displayId) { it.text?.toString() == "Increment" }
            harness.await { harness.displayNode(displayId) { it.text?.toString() == "Count 1" } != null }
            assertTrue(harness.displayNode(displayId) { it.contentDescription?.toString() == "Hidden note" }?.text?.toString() == "kept across takeover")
            val hiddenScreen = harness.success(owner, "screenshot")
            assertEquals(displayId, hiddenScreen.getInt("displayId"))
            harness.evidence.resolve("hidden-screenshot.json").writeText(hiddenScreen.toString(2))
            harness.assertError("unsupported_action", harness.request(owner, "press", JSONObject().put("action", "home")))
            harness.capture("main-during-hidden")
            harness.assertMainScreenPreserved()
            val savedMainIme = harness.shell("settings get secure default_device_input_method").trim()
            assertEquals(mainIme, savedMainIme.takeUnless { it.isEmpty() || it == "null" }
                ?: harness.shell("settings get secure default_input_method").trim())
            harness.assertMainAppVisible()

            val homePackage = harness.shell("cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME")
                .trim().lineSequence().last().substringBefore('/')
            harness.shell("input -d 0 keyevent KEYCODE_HOME")
            harness.await { harness.displayNode(0) { it.packageName?.toString() == homePackage } != null &&
                harness.displayNode(0) { it.text?.toString() == "Android debugging" } == null }
            harness.capture("home")
            harness.shell("input -d 0 keyevent KEYCODE_APP_SWITCH")
            harness.automation.waitForIdle(300, 5000)
            var card: AccessibilityNodeInfo? = null
            harness.await {
                val panel = harness.displayNode(0) { it.isScrollable && it.viewIdResourceName?.endsWith("/overview_panel") == true }
                card = harness.displayNode(0) { node ->
                    val description = node.contentDescription?.toString()
                    description == taskLabel || description?.endsWith(" $taskLabel") == true
                }
                while (card != null && card?.isClickable != true) card = card?.parent
                val selected = card
                if (panel == null) false else if (selected == null) {
                    assertTrue("Recents must scroll to task $taskId", panel.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD))
                    harness.automation.waitForIdle(200, 5000)
                    false
                } else {
                    val bounds = Rect().also(selected::getBoundsInScreen)
                    val viewport = Rect().also(panel::getBoundsInScreen)
                    if (abs(bounds.centerX() - viewport.centerX()) <= viewport.width() / 4) true else {
                        val direction = if (bounds.centerX() < viewport.centerX()) AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                            else AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                        assertTrue("Recents must scroll to the fixture card", panel.performAction(direction))
                        harness.automation.waitForIdle(200, 5000)
                        false
                    }
                }
            }
            harness.capture("recents")
            val waitStarted = CountDownLatch(1)
            val waiting = executor.submit<JSONObject> {
                harness.request(owner, "wait", JSONObject().put("idle", true).put("quietMs", 10000), 20_000) { waitStarted.countDown() }
            }
            assertTrue("The hidden wait must be in flight before takeover", waitStarted.await(5, TimeUnit.SECONDS))
            val cardBounds = Rect().also(checkNotNull(card)::getBoundsInScreen)
            harness.shell("input -d 0 tap ${cardBounds.centerX()} ${cardBounds.centerY()}")
            harness.await { harness.displayNode(0) { it.packageName?.toString() == harness.instrumentation.context.packageName && it.text?.toString() == taskLabel } != null }
            harness.await { harness.shell("settings get secure default_input_method").trim() == mainIme }
            assertTrue(harness.displayNode(0) { it.contentDescription?.toString() == "Hidden note" }?.text?.toString() == "kept across takeover")
            assertTrue(harness.displayNode(0) { it.text?.toString() == "Count 1" } != null)
            harness.capture("main-after-takeover")
            val interrupted = waiting.get(10, TimeUnit.SECONDS)
            assertFalse(interrupted.toString(), interrupted.getBoolean("ok"))
            assertTrue(interrupted.toString(), interrupted.getJSONObject("error").getString("code") in
                setOf("user_takeover", "hidden_target_required"))
            harness.await { (testHiddenApps().checkAvailable(owner, DisplayPolicy.PhysicalAllowed) as? Result.Failure)?.error?.code == "user_takeover" }
            harness.assertError("user_takeover", harness.request(owner, "screenshot"))
            harness.assertError("user_takeover", harness.request(owner, "tap", JSONObject()
                .put("screenshotId", hiddenScreen.getString("screenshotId")).put("x", 1).put("y", 1)))
            assertTrue(harness.displayNode(0) { it.text?.toString() == "Count 1" } != null)
            harness.await { harness.app.getSystemService(DisplayManager::class.java).getDisplay(displayId) == null }
            val tasks = harness.shell("dumpsys activity activities")
            harness.evidence.resolve("tasks-after-takeover.txt").writeText(tasks)
            assertTrue("The same task must be on display 0", Regex("(?:#| t)$taskId\\b").containsMatchIn(tasks.substringAfter("Display #0").substringBefore("Display #")))
            harness.success(owner, "intent", JSONObject().put("hidden", false).put("component", "${harness.app.packageName}/com.zoffl.android.bot.MainActivity"))
            harness.await { harness.displayNode(0) { it.packageName?.toString() == harness.app.packageName } != null }
            helperCoverage.disconnect().assertSuccess()
            harness.await { testDeviceControl().state.value !is Readiness.Ready }
            assertFalse(harness.app.getSharedPreferences("adb", Context.MODE_PRIVATE).getBoolean("enabled", false))
            testAdbSetup().start()
            assertFalse(testAdbConnection().state.value is AdbConnectionState.Connected)
            harness.assertError("disconnected", harness.request(owner, "intent", JSONObject().put("hidden", true)
                .put("component", "${harness.instrumentation.context.packageName}/com.zoffl.android.bot.HiddenLaunchActivity")))
            harness.assertError("disconnected", harness.request(owner, "screenshot"))
            assertTrue(harness.displayNode(0) { it.packageName?.toString() == harness.app.packageName } != null)
            harness.evidence.resolve("result.json").writeText(JSONObject().put("hiddenDisplayId", displayId)
                .put("taskId", taskId).put("mainScreenPreserved", true).put("statePreserved", true)
                .put("savedConnectionRestored", restoreConnection)
                .put("takeoverStopsControl", true).put("failedHiddenLaunchStaysHidden", true).toString(2))
        } finally {
            testDeviceSocketGateway().release(socketRetention)
            testDeviceControl().unregister(owner)
            executor.shutdownNow()
            helperCoverage.disconnect().assertSuccess()
            testAdbSetup().start()
            try {
                harness.cleanupFixtures()
            } finally {
                harness.restore("enabled_accessibility_services", previousServices)
                harness.restore("accessibility_enabled", previousEnabled)
            }
        }
    }

    @Test
    fun hiddenTargetsRemainIsolatedAfterFailedLaunchAndReconnect() = runBlocking {
        val previousServices = harness.shell("settings get secure enabled_accessibility_services").trim()
        val previousEnabled = harness.shell("settings get secure accessibility_enabled").trim()
        val socketRetention = testDeviceSocketGateway().retain().assertSuccess()
        val owner = testDeviceControl().register(DisplayPolicy.PhysicalAllowed)
        val port = (InstrumentationRegistry.getArguments().getString("adbPort") ?: "5555").toInt()
        try {
            harness.cleanupFixtures()
            harness.shell("settings delete secure enabled_accessibility_services")
            harness.shell("settings put secure accessibility_enabled 0")
            harness.connect(port).assertSuccess()
            harness.await { testDeviceControl().state.value is Readiness.Ready }
            harness.assertError("hidden_launch_failed", harness.request(owner, "intent", JSONObject().put("hidden", true)
                .put("component", "${harness.app.packageName}/com.zoffl.android.bot.MissingActivity")))
            harness.assertError("hidden_launch_failed", harness.request(owner, "screenshot"))
            harness.success(owner, "release")
            assertEquals(0, harness.success(owner, "screenshot").getInt("displayId"))
            val args = JSONObject().put("hidden", true)
                .put("component", "${harness.instrumentation.context.packageName}/com.zoffl.android.bot.HiddenLaunchActivity")
            val launched = harness.success(owner, "intent", args)
            val associations = harness.shell("cmd companiondevice list 0")
            val frame = harness.success(owner, "screenshot")
            assertEquals(launched.getInt("displayId"), frame.getInt("displayId"))
            val relaunched = harness.success(owner, "intent", args)
            assertEquals(frame.getInt("displayId"), relaunched.getInt("displayId"))
            assertEquals(frame.getInt("displayId"), harness.success(owner, "screenshot").getInt("displayId"))
            harness.assertError("intent_failed", harness.request(owner, "intent", JSONObject()
                .put("hidden", false)
                .put("component", "${harness.app.packageName}/com.zoffl.android.bot.MissingActivity")))
            assertEquals(frame.getInt("displayId"), harness.success(owner, "screenshot").getInt("displayId"))
            helperCoverage.disconnect().assertSuccess()
            harness.await { testDeviceControl().state.value !is Readiness.Ready }
            harness.connect(port).assertSuccess()
            harness.await { testDeviceControl().state.value is Readiness.Ready }
            harness.assertError("adb_disconnected", harness.request(owner, "screenshot"))
            harness.assertError("adb_disconnected", harness.request(owner, "type", JSONObject().put("value", "must stay hidden")))
            assertTrue(harness.success(owner, "intent", args).getInt("displayId") > 0)
            assertEquals(associations, harness.shell("cmd companiondevice list 0"))
            assertTrue(harness.success(owner, "screenshot").getInt("displayId") > 0)
        } finally {
            testDeviceSocketGateway().release(socketRetention)
            testDeviceControl().unregister(owner)
            helperCoverage.disconnect().assertSuccess()
            try {
                harness.cleanupFixtures()
            } finally {
                harness.restore("enabled_accessibility_services", previousServices)
                harness.restore("accessibility_enabled", previousEnabled)
            }
        }
    }

    @Test
    fun hiddenDisplayIsReusedAcrossFinishReleaseStopUnregisterAndFailedLaunch() = runBlocking {
        val socketRetention = testDeviceSocketGateway().retain().assertSuccess()
        val owners = List(4) { testDeviceControl().register(DisplayPolicy.VirtualOnly) }
        val physical = testDeviceControl().register(DisplayPolicy.PhysicalAllowed)
        val args = JSONObject().put("component", "${harness.instrumentation.context.packageName}/com.zoffl.android.bot.HiddenLaunchActivity")
        val port = (InstrumentationRegistry.getArguments().getString("adbPort") ?: "5555").toInt()
        try {
            harness.cleanupFixtures()
            harness.connect(port).assertSuccess()
            harness.await { testDeviceControl().state.value is Readiness.Ready }
            val first = harness.success(owners[0], "intent", args)
            val displayId = first.getInt("displayId")
            val oldFrame = harness.success(owners[0], "screenshot")
            harness.assertError("busy", harness.request(owners[1], "intent", args))
            testDeviceControl().finish(owners[0])
            assertEquals(displayId, harness.success(owners[1], "intent", args).getInt("displayId"))
            val fresh = harness.success(owners[1], "screenshot")
            assertFalse(oldFrame.getString("screenshotId") == fresh.getString("screenshotId"))
            harness.assertError("stale_screenshot", harness.request(owners[1], "tap", JSONObject()
                .put("screenshotId", oldFrame.getString("screenshotId")).put("x", 1).put("y", 1)))
            harness.success(owners[1], "release")
            harness.assertError("hidden_target_required", harness.request(owners[0], "screenshot"))
            assertEquals(displayId, harness.success(owners[0], "intent", args).getInt("displayId"))
            testDeviceControl().stop()
            harness.assertError("cancelled", harness.request(owners[0], "screenshot"))
            var nextLaunch: JSONObject? = null
            harness.await {
                val response = harness.request(owners[2], "intent", args)
                if (response.getBoolean("ok")) {
                    nextLaunch = response.getJSONObject("result")
                    true
                } else {
                    harness.assertError("busy", response)
                    false
                }
            }
            assertEquals(displayId, checkNotNull(nextLaunch).getInt("displayId"))
            testDeviceControl().unregister(owners[2])
            assertEquals(displayId, harness.success(owners[3], "intent", args).getInt("displayId"))
            harness.assertError("hidden_launch_failed", harness.request(owners[3], "intent", JSONObject()
                .put("component", "${harness.app.packageName}/com.zoffl.android.bot.MissingActivity")))
            harness.assertError("hidden_launch_failed", harness.request(owners[3], "screenshot"))
            testDeviceControl().finish(owners[3])
            val physicalHidden = testHiddenApps().launch(physical, DisplayPolicy.PhysicalAllowed,
                IntentLaunchSpec(component = args.getString("component"))).assertSuccess()
            assertEquals(displayId, physicalHidden.displayId)
            testHiddenApps().release(physical)
            testHiddenApps().checkAvailable(physical, DisplayPolicy.PhysicalAllowed).assertSuccess()
            testDeviceControl().finish(physical)
            helperCoverage.disconnect().assertSuccess()
            harness.await { testDeviceControl().state.value !is Readiness.Ready }
            harness.connect(port).assertSuccess()
            harness.await { testDeviceControl().state.value is Readiness.Ready }
            harness.assertError("hidden_target_required", harness.request(owners[1], "screenshot"))
            val replacement = harness.success(owners[1], "intent", args).getInt("displayId")
            assertTrue(replacement > 0)
            assertTrue(replacement != displayId)
        } finally {
            testDeviceSocketGateway().release(socketRetention)
            (owners + physical).forEach { testDeviceControl().unregister(it) }
            helperCoverage.disconnect().assertSuccess()
            harness.cleanupFixtures()
        }
    }

    @Test
    fun leasedDisplaysSurviveSixtySecondsAndIdleDisplaysExpireWithTasks() = runBlocking {
        val socketRetention = testDeviceSocketGateway().retain().assertSuccess()
        val owner = testDeviceControl().register(DisplayPolicy.VirtualOnly)
        val next = testDeviceControl().register(DisplayPolicy.VirtualOnly)
        val args = JSONObject().put("component", "${harness.instrumentation.context.packageName}/com.zoffl.android.bot.HiddenLaunchActivity")
        val manager = harness.app.getSystemService(DisplayManager::class.java)
        val port = (InstrumentationRegistry.getArguments().getString("adbPort") ?: "5555").toInt()
        try {
            harness.cleanupFixtures()
            harness.connect(port).assertSuccess()
            harness.await { testDeviceControl().state.value is Readiness.Ready }
            val displayId = harness.success(owner, "intent", args).getInt("displayId")
            delay(60_100)
            assertEquals(displayId, harness.success(owner, "screenshot").getInt("displayId"))
            testDeviceControl().finish(owner)
            assertEquals(displayId, harness.success(next, "intent", args).getInt("displayId"))
            delay(60_100)
            assertEquals(displayId, harness.success(next, "screenshot").getInt("displayId"))
            val releasedAt = SystemClock.elapsedRealtime()
            testDeviceControl().finish(next)
            delay(59_000)
            assertTrue(manager.getDisplay(displayId) != null)
            assertTrue(harness.shell("dumpsys activity activities").substringAfter("Display #$displayId").substringBefore("Display #")
                .contains("HiddenLaunchActivity"))
            harness.await { manager.getDisplay(displayId) == null }
            assertTrue(SystemClock.elapsedRealtime() - releasedAt >= 60_000)
        } finally {
            testDeviceSocketGateway().release(socketRetention)
            testDeviceControl().unregister(owner)
            testDeviceControl().unregister(next)
            helperCoverage.disconnect().assertSuccess()
            harness.cleanupFixtures()
        }
    }
}
