package com.zoffl.android.bot

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Rect
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.filters.LargeTest
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.readiness.Readiness
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@LargeTest
class VirtualDisplayMainKeyboardTest {
    @get:Rule(order = 1) val helperCoverage = HiddenHelperCoverageRule()
    @get:Rule(order = 0) val screenCredential = DisposableScreenCredentialRule()
    @get:Rule(order = 2) val handwriting = withoutStylusHandwriting()

    private val harness = HiddenLaunchHarness(helperCoverage)

    private fun assertMainKeyboardUndisturbed(stage: String, virtualDisplayId: Int, botIme: String) {
        val topFocus = Regex("""mTopFocusedDisplayId=(\d+)""").find(harness.shell("dumpsys window"))?.groupValues?.get(1)?.toInt()
        assertEquals("Stage=$stage top focused display moved away from Display 0", 0, topFocus)
        val imeDump = harness.shell("dumpsys input_method")
        val curClientDisplay = Regex("""mCurClient=ClientState\{[^}]*mSelfReportedDisplayId=(\d+)""").find(imeDump)?.groupValues?.get(1)?.toInt()
        assertEquals("Stage=$stage IME client moved off Display 0", 0, curClientDisplay)
        assertFalse("Stage=$stage bot IME was bound", imeDump.contains("mCurMethodId=$botIme") || imeDump.contains("curId=$botIme"))
        harness.await { harness.automation.windowsOnAllDisplays[virtualDisplayId].orEmpty().isNotEmpty() }
        assertFalse(
            "Stage=$stage software IME window appeared on virtual display $virtualDisplayId",
            harness.automation.windowsOnAllDisplays[virtualDisplayId].orEmpty().any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD },
        )
    }

    @Test
    fun virtualDisplayWorkDoesNotInterruptMainScreenKeyboard() = runBlocking {
        val owner = testDeviceControl().register(DisplayPolicy.PhysicalAllowed)
        val socketRetention = testDeviceSocketGateway().retain().assertSuccess()
        val reply = "com.zoffl.android.bot.VK_FIXTURE_${UUID.randomUUID()}"
        val fixtureState = AtomicReference<Intent>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) { fixtureState.set(intent) }
        }
        harness.app.registerReceiver(receiver, IntentFilter(reply), Context.RECEIVER_EXPORTED)
        val botIme = ComponentName(harness.app.packageName, "com.zoffl.android.bot.AdbInputMethod").flattenToShortString()
        val testPkg = harness.instrumentation.context.packageName
        try {
            val port = InstrumentationRegistry.getArguments().getString("adbPort", "5555").toInt()
            harness.connect(port).assertSuccess()
            harness.await { testDeviceControl().state.value is Readiness.Ready }

            harness.success(owner, "intent", JSONObject().put("hidden", false).put("component", "$testPkg/com.zoffl.android.bot.AdbControlActivity"))
            harness.await { harness.displayNode(0) { it.contentDescription?.toString() == "ADB editor" } != null }
            val mainBounds = Rect().also { checkNotNull(harness.displayNode(0) { n -> n.contentDescription?.toString() == "ADB editor" }).getBoundsInScreen(it) }
            val mainFrame = harness.success(owner, "screenshot")
            harness.success(
                owner,
                "tap",
                JSONObject()
                    .put("screenshotId", mainFrame.getString("screenshotId"))
                    .put("x", mainBounds.exactCenterX() / mainFrame.getDouble("scaleX"))
                    .put("y", mainBounds.exactCenterY() / mainFrame.getDouble("scaleY")),
            )
            harness.await { Regex("""mCurClient=ClientState\{[^}]*mSelfReportedDisplayId=0\b""").containsMatchIn(harness.shell("dumpsys input_method")) }

            val launch = harness.success(
                owner,
                "intent",
                JSONObject()
                    .put("hidden", true)
                    .put("component", "$testPkg/com.zoffl.android.bot.VirtualKeyboardFixtureActivity")
                    .put("extras", JSONObject().put("replyAction", reply).put("replyPackage", harness.app.packageName)),
            )
            val virtualDisplayId = launch.getInt("displayId")
            assertTrue(virtualDisplayId > 0)
            withTimeout(10000) { while ((fixtureState.get()?.getIntExtra("customY", 0) ?: 0) <= 0) delay(50) }

            val virtualFrame = harness.success(owner, "screenshot")
            fun point(prefix: String) = JSONObject()
                .put("screenshotId", virtualFrame.getString("screenshotId"))
                .put("x", fixtureState.get().getIntExtra("${prefix}X", 0) / virtualFrame.getDouble("scaleX"))
                .put("y", fixtureState.get().getIntExtra("${prefix}Y", 0) / virtualFrame.getDouble("scaleY"))

            harness.success(owner, "tap", point("input"))
            val unicodeValue = "Hello \u4f60\u597d \ud83d\ude80\nLine 2"
            harness.withoutAutomation(virtualDisplayId) {
                harness.success(owner, "type", JSONObject().put("value", unicodeValue))
                harness.success(owner, "editor-action")
            }
            withTimeout(5000) { while (fixtureState.get().getStringExtra("text") != unicodeValue || fixtureState.get().getIntExtra("edits", 0) < 1) delay(50) }
            assertMainKeyboardUndisturbed("after-standard-input", virtualDisplayId, botIme)

            harness.success(owner, "tap", point("custom"))
            harness.withoutAutomation(virtualDisplayId) {
                harness.success(owner, "type", JSONObject().put("value", "First 9%"))
                harness.success(owner, "type", JSONObject().put("value", "Replaced"))
                harness.success(owner, "editor-action")
            }
            withTimeout(5000) { while (fixtureState.get().getStringExtra("customText") != "Replaced" || fixtureState.get().getIntExtra("customEdits", 0) < 1) delay(50) }
            assertMainKeyboardUndisturbed("after-custom-fallback", virtualDisplayId, botIme)

            harness.shell("input -d 0 text MainStillWorks")
            harness.await { harness.displayNode(0) { it.contentDescription?.toString() == "ADB editor" }?.text?.toString() == "MainStillWorks" }
        } finally {
            harness.app.unregisterReceiver(receiver)
            testDeviceSocketGateway().release(socketRetention)
            testDeviceControl().unregister(owner)
            helperCoverage.disconnect().assertSuccess()
            harness.shell("am start -W -f 0x18000000 -n $testPkg/com.zoffl.android.bot.AdbControlActivity --ez cleanup true")
        }
    }
}
