package com.zoffl.mybot

import android.app.KeyguardManager
import android.app.UiAutomation
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.device.DeviceControl
import com.zoffl.mybot.device.HiddenApps
import com.zoffl.mybot.schedule.ScheduleTasks
import com.zoffl.mybot.settings.CredentialKind
import com.zoffl.mybot.settings.CredentialStatus
import com.zoffl.mybot.settings.ScreenCredentialDraft
import com.zoffl.mybot.settings.ScreenCredentials
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class ScreenUnlockIntegrationTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext
    private val arguments = InstrumentationRegistry.getArguments()
    private val credentials = ScreenCredentials.get(app)
    private val schedules = ScheduleTasks.get(app)

    @Test
    fun scheduledHiddenPinActionWakesAndUnlocks() = prove(CredentialKind.Pin, false)

    @Test
    fun scheduledHiddenAutoConfirmPinActionWakesAndUnlocks() {
        assumeTrue(arguments.getString("screenUnlockAutoConfirmFixture") == "true")
        prove(CredentialKind.Pin, false, true)
    }

    @Test
    fun scheduledHiddenPasswordActionPreservesSpacesAndPercent() = prove(CredentialKind.Password, false)

    @Test
    fun wrongPinBlocksRepeatedScheduledActionsAndReconnect() = prove(CredentialKind.Pin, true)

    private fun prove(kind: CredentialKind, wrong: Boolean, preconfigured: Boolean = false) = runBlocking {
        assumeTrue(arguments.getString("screenUnlockFixture") == "true")
        assumeTrue(android.os.Build.FINGERPRINT.contains("generic") || android.os.Build.MODEL.contains("sdk_gphone"))
        val keyguard = app.getSystemService(KeyguardManager::class.java)
        assertEquals("The disposable emulator credential does not match the fixture", preconfigured, keyguard.isDeviceSecure)
        var automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val secret = if (kind == CredentialKind.Pin) { if (preconfigured) "827410" else "8274" } else "Phone 9%Test"
        val command = if (kind == CredentialKind.Pin) "set-pin" else "set-password"
        if (!preconfigured) {
            val configured = shell(automation, "locksettings $command '$secret'").contains("set to")
            assertTrue("Could not configure the disposable credential", configured)
        }
        val taskIds = mutableListOf<String>()
        val reply = "com.zoffl.mybot.UNLOCK_PROOF_${UUID.randomUUID()}"
        val launched = CountDownLatch(1)
        var displayId = -1
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                displayId = intent.getIntExtra("displayId", -1)
                launched.countDown()
            }
        }
        app.registerReceiver(receiver, IntentFilter(reply), Context.RECEIVER_EXPORTED)
        try {
            shell(automation, "appops set ${app.packageName} SCHEDULE_EXACT_ALARM allow")
            credentials.save(ScreenCredentialDraft(kind, (if (wrong) "138592" else secret).toCharArray()))
            DeviceControl.start(app)
            if (!HiddenApps.connected.value) HiddenApps.connect(arguments.getString("adbPort", "5555").toInt())
            withTimeout(10000) { DeviceControl.connected.first { it } }
            fun add(): String {
                val result = schedules.command(UUID.randomUUID().toString(), Json.parseToJsonElement(JSONObject()
                    .put("operation", "add").put("name", "Screen unlock proof")
                    .put("at", Instant.now().plusSeconds(3).toString()).put("cwd", "/workspace").put("timeoutSeconds", 30)
                    .put("action", JSONObject().put("type", "intent").put("intent", JSONObject()
                        .put("hidden", true).put("component", "${instrumentation.context.packageName}/com.zoffl.mybot.UnlockProbeActivity")
                        .put("extras", JSONObject().put("replyAction", reply).put("replyPackage", app.packageName)))).toString()).jsonObject)
                return JSONObject(result.toString()).getJSONObject("task").getString("id").also(taskIds::add)
            }
            shell(automation, "input keyevent 223")
            withTimeout(5000) { while (!keyguard.isDeviceLocked) delay(50) }
            UiAutomation::class.java.getMethod("destroy").invoke(automation)
            val first = add()
            val result = waitFor(first)
            if (wrong) {
                assertEquals("failed", result.getString("status"))
                assertTrue(credentials.status.value is CredentialStatus.NeedsAttention)
                assertEquals("failed", waitFor(add()).getString("status"))
                HiddenApps.disconnect()
                HiddenApps.connect(arguments.getString("adbPort", "5555").toInt())
                withTimeout(10000) { DeviceControl.connected.first { it } }
                assertEquals("failed", waitFor(add()).getString("status"))
                assertEquals(1L, launched.count)
                assertTrue(keyguard.isDeviceLocked)
            } else {
                assertEquals("dispatched", result.getString("status"))
                assertTrue("The scheduled fixture did not launch", launched.await(5, TimeUnit.SECONDS))
                assertTrue("The fixture must run on a hidden display", displayId > 0)
                assertFalse(keyguard.isDeviceLocked)
                assertFalse(keyguard.isKeyguardLocked)
                assertTrue(app.getSystemService(PowerManager::class.java).isInteractive)
                assertEquals(CredentialStatus.Stored(kind), credentials.status.value)
            }
        } finally {
            taskIds.forEach { schedules.command(UUID.randomUUID().toString(), Json.parseToJsonElement(JSONObject().put("operation", "delete").put("id", it).toString()).jsonObject) }
            app.unregisterReceiver(receiver)
            automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
            assertTrue("Could not clear the disposable credential", shell(automation, "locksettings clear --old '$secret'").contains("cleared"))
            credentials.remove()
            shell(automation, "input keyevent 224")
            shell(automation, "wm dismiss-keyguard")
        }
    }

    private suspend fun waitFor(id: String): JSONObject = withTimeout(45000) {
        while (true) {
            val result = schedules.command(UUID.randomUUID().toString(), Json.parseToJsonElement("{\"operation\":\"list\"}").jsonObject)
            val tasks = JSONObject(result.toString()).getJSONArray("tasks")
            for (index in 0 until tasks.length()) {
                val task = tasks.getJSONObject(index)
                val run = task.optJSONObject("lastRun")
                if (task.getString("id") == id && run != null && run.optString("status") != "running") return@withTimeout run
            }
            delay(100)
        }
        error("Unreachable")
    }

    private fun shell(automation: UiAutomation, command: String): String {
        val pipes = automation.executeShellCommandRw("sh")
        ParcelFileDescriptor.AutoCloseOutputStream(pipes[1]).bufferedWriter().use {
            it.write(command)
            it.newLine()
        }
        return ParcelFileDescriptor.AutoCloseInputStream(pipes[0]).bufferedReader().use { it.readText() }
    }
}
