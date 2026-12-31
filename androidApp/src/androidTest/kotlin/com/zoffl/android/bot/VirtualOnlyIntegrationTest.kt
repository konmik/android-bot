package com.zoffl.android.bot

import com.zoffl.android.bot.stateful.device.AdbConnectionState
import com.zoffl.android.bot.stateful.readiness.Readiness

import com.zoffl.android.bot.result.assertSuccess

import android.app.KeyguardManager
import android.app.UiAutomation
import android.os.ParcelFileDescriptor
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.BitmapFactory
import android.hardware.display.DisplayManager
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.view.Display
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import androidx.test.filters.LargeTest
import android.os.Build

@LargeTest
class VirtualOnlyIntegrationTest {
    @get:Rule(order = 1)
    val helperCoverage = HiddenHelperCoverageRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext
    private val arguments = InstrumentationRegistry.getArguments()

    @Test
    fun lockedPhysicalDisplayStaysOffThroughVirtualInputAndTargetLoss(): Unit = runBlocking {
        assumeTrue(Build.FINGERPRINT.contains("generic") || Build.MODEL.contains("sdk_gphone"))
        val keyguard = app.getSystemService(KeyguardManager::class.java)
        assertFalse("The disposable emulator already has a screen credential", keyguard.isDeviceSecure)
        var automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val port = arguments.getString("adbPort", "5555").toInt()
        val socketRetention = testDeviceSocketGateway().retain().assertSuccess()
        try {
            if (testAdbConnection().state.value !is AdbConnectionState.Connected) helperCoverage.connect(port, automation).assertSuccess()
            withTimeout(15000) { testDeviceControl().state.first { it is Readiness.Ready } }
            val secret = "8274"
            assertTrue(shell(automation, "locksettings set-pin $secret").contains("set to"))
            try {
                shell(automation, "input -d 0 keyevent 223")
                withTimeout(5000) {
                    while (!keyguard.isDeviceLocked || !keyguard.isKeyguardLocked ||
                        app.getSystemService(DisplayManager::class.java).getDisplay(0).state != Display.STATE_OFF) delay(50)
                }
                UiAutomation::class.java.getMethod("destroy").invoke(automation)
                prove(keyguard, port)
            } finally {
                automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
                assertTrue("Could not clear the disposable credential", shell(automation, "locksettings clear --old $secret").contains("cleared"))
                shell(automation, "input -d 0 keyevent 224")
                shell(automation, "wm dismiss-keyguard")
            }
        } finally {
            testDeviceSocketGateway().release(socketRetention)
        }
    }

    private suspend fun prove(keyguard: KeyguardManager, port: Int) {
        fun dark() {
            assertEquals(Display.STATE_OFF, app.getSystemService(DisplayManager::class.java).getDisplay(0).state)
            assertTrue(keyguard.isDeviceLocked)
            assertTrue(keyguard.isKeyguardLocked)
        }
        dark()
        val owner = testDeviceControl().register(DisplayPolicy.VirtualOnly)
        val reply = "com.zoffl.android.bot.VIRTUAL_PROOF_${UUID.randomUUID()}"
        val state = AtomicReference<Intent>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) { state.set(intent) }
        }
        app.registerReceiver(receiver, IntentFilter(reply), Context.RECEIVER_EXPORTED)
        fun success(command: String, args: JSONObject = JSONObject()): JSONObject {
            val response = request(owner, command, args)
            assertTrue(response.toString(), response.getBoolean("ok"))
            dark()
            return response.getJSONObject("result")
        }
        fun denied(command: String, args: JSONObject = JSONObject(), code: String? = null) {
            val response = request(owner, command, args)
            assertFalse(response.toString(), response.getBoolean("ok"))
            if (code != null) assertEquals(response.toString(), code, response.getJSONObject("error").getString("code"))
            dark()
        }
        val intent = JSONObject().put("component", "${instrumentation.context.packageName}/com.zoffl.android.bot.VirtualControlActivity")
            .put("extras", JSONObject().put("replyAction", reply).put("replyPackage", app.packageName))
        try {
            denied("screenshot", code = "hidden_target_required")
            denied("intent", JSONObject(intent.toString()).put("hidden", false), "policy_denied")
            for (action in listOf("power", "home", "recents", "notifications", "quick-settings")) {
                denied("press", JSONObject().put("action", action), "policy_denied")
            }
            val launch = success("intent", intent)
            assertTrue(launch.getInt("displayId") > 0)
            withTimeout(10000) { while ((state.get()?.getIntExtra("inputY", 0) ?: 0) <= 0) delay(50) }
            var frame = JSONObject()
            withTimeout(10000) {
                while (true) {
                    frame = success("screenshot")
                    val bitmap = BitmapFactory.decodeFile(File(app.filesDir, "device-control/screenshots/${frame.getString("path").substringAfterLast('/')}").path)
                    assertNotNull(bitmap)
                    val pixels = IntArray(bitmap.width * bitmap.height)
                    bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                    val drawn = pixels.toSet().size > 8
                    bitmap.recycle()
                    if (drawn) break
                    delay(100)
                }
            }
            fun point(prefix: String): JSONObject = JSONObject().put("screenshotId", frame.getString("screenshotId"))
                .put("x", state.get().getIntExtra(prefix + "X", 0) / frame.getDouble("scaleX"))
                .put("y", state.get().getIntExtra(prefix + "Y", 0) / frame.getDouble("scaleY"))
            denied("batch", JSONObject().put("actions", JSONArray()
                .put(JSONObject().put("command", "tap").put("args", point("tap")))
                .put(JSONObject().put("command", "press").put("args", JSONObject().put("action", "home")))), "policy_denied")
            assertEquals(0, state.get().getIntExtra("taps", -1))
            success("swipe", JSONObject().put("screenshotId", frame.getString("screenshotId"))
                .put("x1", 5).put("y1", frame.getInt("height") / 2).put("x2", 5).put("y2", frame.getInt("height") / 2 - 25).put("durationMs", 150))
            success("tap", point("tap"))
            withTimeout(5000) { while (state.get().getIntExtra("taps", 0) != 1) delay(50) }
            success("tap", point("input"))
            success("type", JSONObject().put("value", "Virtual input 9% spaces"))
            withTimeout(5000) { while (state.get().getStringExtra("text") != "Virtual input 9% spaces") delay(50) }
            success("editor-action")
            withTimeout(5000) { while (state.get().getIntExtra("edits", 0) < 1) delay(50) }
            success("screenshot")
            success("press", JSONObject().put("action", "back"))
            denied("intent", JSONObject().put("component", "missing.app/.Missing"))
            denied("screenshot")
            success("intent", intent)
            success("release")
            denied("screenshot", code = "hidden_target_required")
            success("intent", intent)
            helperCoverage.disconnect().assertSuccess()
            helperCoverage.reconnect(port).assertSuccess()
            withTimeout(15000) { testDeviceControl().state.first { it is Readiness.Ready } }
            denied("screenshot")
            success("intent", intent)
            success("screenshot")
        } finally {
            testDeviceControl().unregister(owner)
            app.unregisterReceiver(receiver)
            dark()
        }
    }

    private fun shell(automation: UiAutomation, command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
        automation.executeShellCommand(command)
    ).bufferedReader().use { it.readText() }

    private fun request(owner: String, command: String, args: JSONObject): JSONObject = LocalSocket().use { socket ->
        socket.connect(LocalSocketAddress(File(app.filesDir, "device-control/control.sock").absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
        socket.soTimeout = 50000
        socket.outputStream.write((JSONObject().put("id", UUID.randomUUID().toString()).put("owner", owner)
            .put("command", command).put("args", args).put("timeoutMs", 45000).toString() + "\n").toByteArray())
        socket.outputStream.flush()
        JSONObject(socket.inputStream.bufferedReader().readLine())
    }
}
