package com.zoffl.android.bot.device

import android.app.Application
import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.gateway.device.HiddenCaptureResult
import com.zoffl.android.bot.gateway.device.HiddenCommandAction
import com.zoffl.android.bot.gateway.device.HiddenDisplayDescription
import com.zoffl.android.bot.gateway.device.HiddenDisplayGeometry
import com.zoffl.android.bot.gateway.device.HiddenDisplayLaunch
import com.zoffl.android.bot.gateway.device.HiddenInputLease
import com.zoffl.android.bot.gateway.device.HiddenProtocolEvent
import com.zoffl.android.bot.gateway.device.HiddenProtocolReply
import com.zoffl.android.bot.gateway.device.HiddenProtocolRequest
import com.zoffl.android.bot.gateway.device.InstalledApp
import com.zoffl.android.bot.gateway.device.InstalledAppLauncher
import com.zoffl.android.bot.gateway.device.IntentExtraValue
import com.zoffl.android.bot.gateway.device.encodeProtocolEvent
import com.zoffl.android.bot.gateway.device.encodeProtocolReply
import com.zoffl.android.bot.gateway.device.encodeReadyEvent
import com.zoffl.android.bot.gateway.device.deviceErrorFromThrowable
import com.zoffl.android.bot.gateway.device.parseProtocolRequest
import com.zoffl.android.bot.gateway.settings.CredentialKind
import com.zoffl.android.bot.result.assertSuccess
import java.lang.reflect.InvocationTargetException
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class, sdk = [34])
class HiddenAppProtocolTest {
    @Test
    fun parsesControlAndUnlockRequests() {
        assertNull(parseProtocolRequest("not-json"))
        assertNull(parseProtocolRequest("""{"operation":"ping"}"""))
        assertEquals(HiddenProtocolRequest.Shutdown("s1"), parseProtocolRequest("""{"id":"s1","operation":"shutdown"}"""))
        assertEquals(HiddenProtocolRequest.Cancel("c1"), parseProtocolRequest("""{"id":"c1","operation":"cancel"}"""))
        assertEquals(
            HiddenProtocolRequest.Preview("p1", true),
            parseProtocolRequest("""{"id":"p1","operation":"preview","args":{"enabled":true}}"""),
        )
        assertEquals(
            HiddenProtocolRequest.VirtualScreenPolicy("v1", true),
            parseProtocolRequest("""{"id":"v1","operation":"virtual-screen-policy","args":{"alwaysOn":true}}"""),
        )

        val unlock = parseProtocolRequest(
            """{"id":"u1","owner":"agent","operation":"unlock-screen","args":{"kind":"Pin","secret":"1234"}}""",
        ) as HiddenProtocolRequest.UnlockScreen
        assertEquals("u1", unlock.id)
        assertEquals("agent", unlock.owner)
        assertEquals(CredentialKind.Pin, unlock.kind)
        assertArrayEquals("1234".toCharArray(), unlock.secret)

        val emptyUnlock = parseProtocolRequest(
            """{"id":"u2","owner":"agent","operation":"unlock-screen"}""",
        ) as HiddenProtocolRequest.UnlockScreen
        assertNull(emptyUnlock.kind)
        assertNull(emptyUnlock.secret)

        val nonStringSecretUnlock = parseProtocolRequest(
            """{"id":"u3","owner":"agent","operation":"unlock-screen","args":{"kind":"Password","secret":123}}""",
        ) as HiddenProtocolRequest.UnlockScreen
        assertEquals(CredentialKind.Password, nonStringSecretUnlock.kind)
        assertNull(nonStringSecretUnlock.secret)
    }

    @Test
    fun parsesCommandActionsAndIntentExtras() {
        val launch = parseProtocolRequest(
            """{"id":"l1","owner":"o1","operation":"launch","args":{"package":"com.example","categories":["cat"],"extras":{"s":"hi","b":true,"i":3,"l":5000000000,"d":1.5,"n":null,"a":[1]}}}""",
        ) as HiddenProtocolRequest.Command
        val spec = (launch.action as HiddenCommandAction.HiddenLaunch).spec.assertSuccess()
        assertEquals("com.example", spec.packageName)
        assertEquals(listOf("cat"), spec.categories)
        assertEquals(IntentExtraValue.Text("hi"), spec.extras["s"])
        assertEquals(IntentExtraValue.Flag(true), spec.extras["b"])
        assertEquals(IntentExtraValue.IntValue(3), spec.extras["i"])
        assertEquals(IntentExtraValue.LongValue(5_000_000_000L), spec.extras["l"])
        assertEquals(IntentExtraValue.DoubleValue(1.5), spec.extras["d"])
        assertEquals(IntentExtraValue.NullValue, spec.extras["n"])
        assertEquals(IntentExtraValue.Text("[1]"), spec.extras["a"])

        val ping = parseProtocolRequest("""{"id":"p0","owner":"o1","operation":"ping"}""") as HiddenProtocolRequest.Command
        assertEquals(HiddenCommandAction.Ping, ping.action)

        val clear = parseProtocolRequest("""{"id":"cl1","owner":"o1","operation":"clear"}""") as HiddenProtocolRequest.Command
        assertEquals(HiddenCommandAction.ReleaseOwner, clear.action)

        val bind = parseProtocolRequest("""{"id":"b1","owner":"o1","operation":"bind-owner","args":{"policy":"VirtualOnly"}}""")
            as HiddenProtocolRequest.Command
        assertEquals(HiddenCommandAction.BindOwner(DisplayPolicy.VirtualOnly), bind.action)

        val apps = parseProtocolRequest("""{"id":"a1","owner":"o1","operation":"apps","args":{"query":"mail"}}""")
            as HiddenProtocolRequest.Command
        assertEquals(HiddenCommandAction.QueryApps("mail"), apps.action)

        val visibleLaunch = parseProtocolRequest("""{"id":"vl1","owner":"o1","operation":"visible-launch"}""")
            as HiddenProtocolRequest.Command
        assertNull((visibleLaunch.action as HiddenCommandAction.VisibleLaunch).spec.assertSuccess().packageName)

        val display = parseProtocolRequest("""{"id":"d1","owner":"o1","operation":"display","args":{"targetGeneration":9}}""")
            as HiddenProtocolRequest.Command
        assertEquals(HiddenCommandAction.DescribeDisplay(9L), display.action)

        val badDisplay = parseProtocolRequest("""{"id":"d2","owner":"o1","operation":"display","args":{"targetGeneration":"bad"}}""")
            as HiddenProtocolRequest.Command
        assertEquals("adb_failed", (badDisplay.action as HiddenCommandAction.Invalid).error.code)

        val capture = parseProtocolRequest("""{"id":"cp1","owner":"o1","operation":"capture"}""")
            as HiddenProtocolRequest.Command
        assertEquals(HiddenCommandAction.CaptureDisplay(null), capture.action)

        val swipe = parseProtocolRequest(
            """{"id":"sw1","owner":"o1","operation":"tap","args":{"x":10.5,"y":20.5,"x2":10.5,"y2":20.5,"durationMs":50,"screenWidth":1080,"screenHeight":2400,"rotation":0,"targetGeneration":7}}""",
        ) as HiddenProtocolRequest.Command
        val swipeAction = swipe.action as HiddenCommandAction.Swipe
        assertEquals(7L, swipeAction.expectedGeneration)
        assertEquals(HiddenDisplayGeometry(0, 0, 1080, 2400), swipeAction.expectedGeometry)

        val missingSwipe = parseProtocolRequest("""{"id":"sw2","owner":"o1","operation":"swipe"}""")
            as HiddenProtocolRequest.Command
        assertEquals("invalid_arguments", (missingSwipe.action as HiddenCommandAction.Invalid).error.code)

        val pressEmpty = parseProtocolRequest("""{"id":"pr1","owner":"o1","operation":"press"}""")
            as HiddenProtocolRequest.Command
        assertEquals(HiddenCommandAction.Press(null, null, ""), pressEmpty.action)

        val pressBack = parseProtocolRequest("""{"id":"pr2","owner":"o1","operation":"press","args":{"action":"back","targetGeneration":3}}""")
            as HiddenProtocolRequest.Command
        assertEquals(HiddenCommandAction.Press(3L, null, "back"), pressBack.action)

        val typeReq = parseProtocolRequest(
            """{"id":"t1","owner":"o1","operation":"type","args":{"inputOwner":"io","inputLease":"ls","inputDeadline":42,"value":"hello"}}""",
        ) as HiddenProtocolRequest.Command
        assertEquals(
            HiddenCommandAction.TypeText(null, null, HiddenInputLease("io", "ls", 42L), "hello"),
            typeReq.action,
        )

        val editorReq = parseProtocolRequest(
            """{"id":"e1","owner":"o1","operation":"editor-action","args":{"inputOwner":"io","inputLease":"ls","inputDeadline":42}}""",
        ) as HiddenProtocolRequest.Command
        assertEquals(
            HiddenCommandAction.EditorAction(null, null, HiddenInputLease("io", "ls", 42L)),
            editorReq.action,
        )

        val unknown = parseProtocolRequest("""{"id":"x1","owner":"o1","operation":"unsupported"}""")
            as HiddenProtocolRequest.Command
        assertEquals("invalid_arguments", (unknown.action as HiddenCommandAction.Invalid).error.code)
    }

    @Test
    fun encodesRepliesEventsAndReadyFrame() {
        val geom = HiddenDisplayGeometry(2, 1, 1080, 2400)
        val launchJson = JSONObject(encodeProtocolReply(HiddenProtocolReply.Launch("r1", HiddenDisplayLaunch(geom, 9, true, 4L))))
        assertTrue(launchJson.getBoolean("ok"))
        assertEquals(2, launchJson.getJSONObject("result").getInt("displayId"))
        assertEquals(9, launchJson.getJSONObject("result").getInt("taskId"))
        assertEquals(4L, launchJson.getJSONObject("result").getLong("generation"))

        val displayJson = JSONObject(encodeProtocolReply(HiddenProtocolReply.Display("r2", HiddenDisplayDescription(geom, null))))
        assertFalse(displayJson.getJSONObject("result").has("taskId"))

        val captureJson = JSONObject(encodeProtocolReply(HiddenProtocolReply.Capture("r3", HiddenCaptureResult(geom, 100, 200, "abc"))))
        assertEquals("abc", captureJson.getJSONObject("result").getString("png"))

        val appsJson = JSONObject(
            encodeProtocolReply(
                HiddenProtocolReply.Apps("r4", listOf(InstalledApp("Demo", "com.demo", listOf(InstalledAppLauncher("Main", "com.demo/.Main"))))),
            ),
        )
        assertEquals("com.demo", appsJson.getJSONObject("result").getJSONArray("apps").getJSONObject(0).getString("package"))

        val emptyJson = JSONObject(encodeProtocolReply(HiddenProtocolReply.SuccessEmpty("r0")))
        assertTrue(emptyJson.getBoolean("ok"))

        val performedJson = JSONObject(encodeProtocolReply(HiddenProtocolReply.Performed("r6")))
        assertTrue(performedJson.getJSONObject("result").getBoolean("performed"))

        val unlockedJson = JSONObject(encodeProtocolReply(HiddenProtocolReply.Unlocked("r7")))
        assertTrue(unlockedJson.getJSONObject("result").getBoolean("unlocked"))

        val failureJson = JSONObject(encodeProtocolReply(HiddenProtocolReply.Failure("r5", DeviceError("screen_unlock_failed", "Failed"), "focus")))
        assertFalse(failureJson.getBoolean("ok"))
        assertEquals("focus", failureJson.getJSONObject("error").getString("stage"))

        val readyJson = JSONObject(encodeReadyEvent(4321, "a".repeat(64), "/app.apk"))
        assertEquals("ready", readyJson.getString("event"))
        assertEquals(4321, readyJson.getInt("reconnectPort"))
        assertEquals("/app.apk", readyJson.getString("sourceDir"))

        assertEquals("preview-inactive", JSONObject(encodeProtocolEvent(HiddenProtocolEvent.PreviewInactive)).getString("event"))
        assertEquals(320, JSONObject(encodeProtocolEvent(HiddenProtocolEvent.PreviewActive(320, 640))).getInt("width"))
        assertEquals(5L, JSONObject(encodeProtocolEvent(HiddenProtocolEvent.Takeover("o1", 5L))).getLong("generation"))
        assertEquals("boom", JSONObject(encodeProtocolEvent(HiddenProtocolEvent.Failed("boom"))).getString("message"))
    }

    @Test
    fun unwrapsInvocationTargetErrors() {
        val wrapped = InvocationTargetException(IllegalStateException("screenshot_failed"))
        val error = deviceErrorFromThrowable(wrapped, "adb_failed")
        assertEquals("screenshot_failed", error.code)
        assertEquals("screenshot_failed", error.message)
    }
}
