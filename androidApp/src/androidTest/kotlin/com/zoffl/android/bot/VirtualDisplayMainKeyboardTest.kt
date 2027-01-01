package com.zoffl.android.bot

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.UiAutomation
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Rect
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.filters.LargeTest
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.readiness.Readiness
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@LargeTest
class VirtualDisplayMainKeyboardTest {
    @get:Rule(order = 1)
    val helperCoverage = HiddenHelperCoverageRule()

    @get:Rule(order = 0)
    val screenCredential = DisposableScreenCredentialRule()

    @get:Rule(order = 2)
    val handwriting = withoutStylusHandwriting()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext

    private fun acquireAutomation(): UiAutomation =
        instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES).apply {
            serviceInfo = serviceInfo.apply {
                flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            }
        }

    private fun destroyAutomation(automation: UiAutomation) {
        UiAutomation::class.java.getMethod("destroy").invoke(automation)
    }

    private inline fun <T> withAutomation(block: (UiAutomation) -> T): T {
        val automation = acquireAutomation()
        return try {
            block(automation)
        } finally {
            destroyAutomation(automation)
        }
    }

    private fun shell(automation: UiAutomation, command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).bufferedReader().use { it.readText() }

    private fun shellOnce(command: String): String = withAutomation { shell(it, command) }

    private fun request(owner: String, command: String, args: JSONObject = JSONObject()): JSONObject =
        LocalSocket().use { socket ->
            socket.connect(LocalSocketAddress(File(app.filesDir, "device-control/control.sock").path, LocalSocketAddress.Namespace.FILESYSTEM))
            socket.soTimeout = 25000
            socket.outputStream.write(
                (JSONObject()
                    .put("id", UUID.randomUUID().toString())
                    .put("owner", owner)
                    .put("command", command)
                    .put("timeoutMs", 20000)
                    .put("args", args)
                    .toString() + "\n").toByteArray(),
            )
            JSONObject(socket.inputStream.bufferedReader().readLine())
        }

    private fun success(owner: String, command: String, args: JSONObject = JSONObject()): JSONObject {
        val response = request(owner, command, args)
        assertTrue(response.toString(), response.getBoolean("ok"))
        return response.getJSONObject("result")
    }

    private fun await(message: () -> String = { "Expected state not observed" }, predicate: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 10000
        while (!predicate() && SystemClock.uptimeMillis() < deadline) Thread.sleep(100)
        assertTrue(message(), predicate())
    }

    private fun find(root: AccessibilityNodeInfo?, predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (root == null || predicate(root)) return root
        for (index in 0 until root.childCount) find(root.getChild(index), predicate)?.let { return it }
        return null
    }

    private fun assertMainKeyboardUndisturbed(stage: String, virtualDisplayId: Int, botIme: String) {
        val windowDump = shellOnce("dumpsys window")
        val topFocus = Regex("""mTopFocusedDisplayId=(\d+)""").find(windowDump)?.groupValues?.get(1)?.toInt()
        assertEquals("Stage=$stage top focused display moved away from main display", 0, topFocus)
        val imeDump = shellOnce("dumpsys input_method")
        val curClientDisplay = Regex("""mCurClient=ClientState\{[^}]*mSelfReportedDisplayId=(\d+)""").find(imeDump)?.groupValues?.get(1)?.toInt()
        assertEquals("Stage=$stage IME client moved off Display 0.\n$imeDump", 0, curClientDisplay)
        assertFalse("Stage=$stage bot IME was bound.\n$imeDump", imeDump.contains("mCurMethodId=$botIme") || imeDump.contains("curId=$botIme"))
        val hasVirtualImeWindow = withAutomation { automation ->
            await({ "Stage=$stage virtual display $virtualDisplayId windows did not populate" }) {
                automation.windowsOnAllDisplays[virtualDisplayId].orEmpty().isNotEmpty()
            }
            automation.windowsOnAllDisplays[virtualDisplayId].orEmpty().any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        }
        assertFalse("Stage=$stage software IME window appeared on virtual display $virtualDisplayId", hasVirtualImeWindow)
    }

    @Test
    fun virtualDisplayWorkDoesNotInterruptMainScreenKeyboard() = runBlocking {
        val owner = testDeviceControl().register(DisplayPolicy.PhysicalAllowed)
        val socketRetention = testDeviceSocketGateway().retain().assertSuccess()
        val reply = "com.zoffl.android.bot.VK_FIXTURE_${UUID.randomUUID()}"
        val fixtureState = AtomicReference<Intent>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                fixtureState.set(intent)
            }
        }
        app.registerReceiver(receiver, IntentFilter(reply), Context.RECEIVER_EXPORTED)
        val botIme = ComponentName(app.packageName, "com.zoffl.android.bot.AdbInputMethod").flattenToShortString()
        try {
            val port = InstrumentationRegistry.getArguments().getString("adbPort", "5555").toInt()
            withAutomation { automation -> helperCoverage.connect(port, automation).assertSuccess() }
            await { testDeviceControl().state.value is Readiness.Ready }

            success(
                owner,
                "intent",
                JSONObject().put("hidden", false).put("component", "${instrumentation.context.packageName}/com.zoffl.android.bot.AdbControlActivity"),
            )
            var mainEditorBounds: Rect? = null
            withAutomation { automation ->
                await {
                    mainEditorBounds = automation.windowsOnAllDisplays[0].orEmpty()
                        .asSequence()
                        .mapNotNull { find(it.root) { n -> n.contentDescription?.toString() == "ADB editor" } }
                        .firstOrNull()
                        ?.let { Rect().also(it::getBoundsInScreen) }
                    mainEditorBounds != null
                }
            }
            val mainFrame = success(owner, "screenshot")
            success(
                owner,
                "tap",
                JSONObject()
                    .put("screenshotId", mainFrame.getString("screenshotId"))
                    .put("x", mainEditorBounds!!.exactCenterX() / mainFrame.getDouble("scaleX"))
                    .put("y", mainEditorBounds!!.exactCenterY() / mainFrame.getDouble("scaleY")),
            )
            await({ "Main screen IME client did not bind to Display 0" }) {
                val dump = shellOnce("dumpsys input_method")
                Regex("""mCurClient=ClientState\{[^}]*mSelfReportedDisplayId=0\b""").containsMatchIn(dump)
            }

            val launch = success(
                owner,
                "intent",
                JSONObject()
                    .put("hidden", true)
                    .put("component", "${instrumentation.context.packageName}/com.zoffl.android.bot.VirtualKeyboardFixtureActivity")
                    .put("extras", JSONObject().put("replyAction", reply).put("replyPackage", app.packageName)),
            )
            val virtualDisplayId = launch.getInt("displayId")
            assertTrue(virtualDisplayId > 0)
            withTimeout(10000) {
                while ((fixtureState.get()?.getIntExtra("customY", 0) ?: 0) <= 0) delay(50)
            }
            assertMainKeyboardUndisturbed("after-hidden-launch", virtualDisplayId, botIme)

            val virtualFrame = success(owner, "screenshot")
            fun point(prefix: String): JSONObject = JSONObject()
                .put("screenshotId", virtualFrame.getString("screenshotId"))
                .put("x", fixtureState.get().getIntExtra(prefix + "X", 0) / virtualFrame.getDouble("scaleX"))
                .put("y", fixtureState.get().getIntExtra(prefix + "Y", 0) / virtualFrame.getDouble("scaleY"))

            success(owner, "tap", point("input"))
            assertMainKeyboardUndisturbed("after-hidden-tap", virtualDisplayId, botIme)

            val unicodeValue = "Hello \u4f60\u597d \ud83d\ude80\nLine 2"
            success(owner, "type", JSONObject().put("value", unicodeValue))
            withTimeout(5000) { while (fixtureState.get().getStringExtra("text") != unicodeValue) delay(50) }
            assertMainKeyboardUndisturbed("after-hidden-type-unicode", virtualDisplayId, botIme)

            success(owner, "editor-action")
            withTimeout(5000) { while (fixtureState.get().getIntExtra("edits", 0) < 1) delay(50) }
            assertMainKeyboardUndisturbed("after-hidden-editor-action", virtualDisplayId, botIme)

            success(owner, "tap", point("custom"))
            assertMainKeyboardUndisturbed("after-custom-tap", virtualDisplayId, botIme)

            success(owner, "type", JSONObject().put("value", "First 9%"))
            withTimeout(5000) { while (fixtureState.get().getStringExtra("customText") != "First 9%") delay(50) }
            assertMainKeyboardUndisturbed("after-custom-fallback-type", virtualDisplayId, botIme)

            success(owner, "type", JSONObject().put("value", "Replaced"))
            withTimeout(5000) { while (fixtureState.get().getStringExtra("customText") != "Replaced") delay(50) }
            assertMainKeyboardUndisturbed("after-custom-fallback-replace", virtualDisplayId, botIme)

            success(owner, "editor-action")
            withTimeout(5000) { while (fixtureState.get().getIntExtra("customEdits", 0) < 1) delay(50) }
            assertMainKeyboardUndisturbed("after-custom-fallback-enter", virtualDisplayId, botIme)

            shellOnce("input -d 0 text MainStillWorks")
            withAutomation { automation ->
                await({ "Main screen editor stopped accepting input" }) {
                    automation.windowsOnAllDisplays[0].orEmpty()
                        .asSequence()
                        .mapNotNull { find(it.root) { n -> n.contentDescription?.toString() == "ADB editor" } }
                        .firstOrNull()
                        ?.text?.toString() == "MainStillWorks"
                }
            }
        } finally {
            app.unregisterReceiver(receiver)
            testDeviceSocketGateway().release(socketRetention)
            testDeviceControl().unregister(owner)
            helperCoverage.disconnect().assertSuccess()
            shellOnce("am start -W -f 0x18000000 -n ${instrumentation.context.packageName}/com.zoffl.android.bot.AdbControlActivity --ez cleanup true")
        }
    }
}
