package com.zoffl.mybot

import android.app.Application
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.schedule.ScheduleTasks
import java.io.File
import java.time.Instant
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.Rule

class ScheduleTest {
    @get:Rule
    val exactAlarms = ExactAlarmAccessRule()

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext.applicationContext as Application
    private val schedules get() = ScheduleTasks.get(app)
    private fun command(args: JSONObject, requestId: String = UUID.randomUUID().toString()) = JSONObject(schedules.command(requestId, Json.parseToJsonElement(args.toString()).jsonObject).toString())
    private fun add(seconds: Long, action: JSONObject, name: String = "Schedule test", timeout: Long = 60): JSONObject = command(JSONObject()
        .put("operation", "add").put("name", name).put("at", Instant.now().plusSeconds(seconds).toString())
        .put("cwd", "/workspace").put("timeoutSeconds", timeout).put("action", action)).getJSONObject("task")
    private fun remove(id: String) { command(JSONObject().put("operation", "delete").put("id", id)) }
    private fun task(id: String): JSONObject? {
        val tasks = command(JSONObject().put("operation", "list")).getJSONArray("tasks")
        return (0 until tasks.length()).map { tasks.getJSONObject(it) }.firstOrNull { it.getString("id") == id }
    }
    private fun waitFor(id: String, status: String, timeout: Long = 90000): JSONObject {
        val until = System.currentTimeMillis() + timeout
        while (System.currentTimeMillis() < until) {
            val task = requireNotNull(task(id))
            val run = task.optJSONObject("lastRun")
            if (run?.optString("status") == status) return run
            if (run?.optString("status") == "failed" && status != "failed") throw AssertionError(run.toString())
            Thread.sleep(100)
        }
        throw AssertionError("Timed out waiting for $status. ${task(id)}")
    }
    private fun access() {
        assertTrue("Exact alarm access is required for schedule tests", app.getSystemService(AlarmManager::class.java).canScheduleExactAlarms())
    }

    @Test
    fun listsCancelsAndDeletesWithoutAccessibility() {
        access()
        val task = add(600, JSONObject().put("type", "shell").put("command", "printf SHOULD_NOT_RUN"))
        val id = task.getString("id")
        try {
            assertEquals("scheduled", requireNotNull(task(id)).getString("status"))
            repeat(2) { assertTrue(command(JSONObject().put("operation", "cancel").put("id", id)).getBoolean("cancelled")) }
            assertEquals("cancelled", requireNotNull(task(id)).getString("status"))
            repeat(2) { assertTrue(command(JSONObject().put("operation", "delete").put("id", id)).getBoolean("deleted")) }
            assertEquals(null, task(id))
        } finally { remove(id) }
    }

    @Test
    fun shellRunsAndBoundsOutput() {
        access()
        val task = add(3, JSONObject().put("type", "shell").put("command", "printf SHELL_STARTED; head -c 20000 /dev/zero | tr '\\0' x; printf SHELL_DONE"))
        val id = task.getString("id")
        try {
            val run = waitFor(id, "completed")
            val output = run.getString("output")
            assertTrue(output, output.endsWith("SHELL_DONE"))
            assertTrue(output.length <= 16384)
            val runId = run.getString("id")
            val replay = Intent(app, com.zoffl.mybot.schedule.ScheduleService::class.java)
                .putExtra("id", id).putExtra("generation", task.getString("generation")).putExtra("due", task.getString("nextRunAt"))
            app.startForegroundService(replay)
            Thread.sleep(500)
            assertEquals(runId, requireNotNull(task(id)).getJSONObject("lastRun").getString("id"))
        } finally { remove(id) }
    }

    @Test
    fun bundledCliListsCreatesCancelsAndDeletesTasks() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("embeddedLinux") == "true")
        access()
        val path = "/tmp/schedule-cli-${UUID.randomUUID()}.json"
        val at = Instant.now().plusSeconds(600)
        val script = """
            set -eu
            id=''
            trap 'if [ -n "${'$'}id" ]; then schedule delete "${'$'}id" >/dev/null; fi; rm -f "$path"' EXIT
            schedule status | jq -e '.ok and .result.exactAlarmsAllowed'
            schedule list | jq -e '.ok and (.result.tasks | type == "array")'
            schedule add --at '$at' --shell 'printf SHOULD_NOT_RUN' > '$path'
            jq -e '.ok' '$path'
            id=${'$'}(jq -r '.result.task.id' '$path')
            schedule cancel "${'$'}id" | jq -e '.ok and .result.cancelled'
            schedule delete "${'$'}id" | jq -e '.ok and .result.deleted'
            printf SCHEDULE_CLI_OK
        """.trimIndent()
        val scheduled = add(3, JSONObject().put("type", "shell").put("command", script))
        val id = scheduled.getString("id")
        try {
            assertTrue(waitFor(id, "completed").getString("output").endsWith("SCHEDULE_CLI_OK"))
        } finally { remove(id) }
    }

    @Test
    fun timeoutKillsShellChildren() {
        access()
        val markerName = "schedule-timeout-${UUID.randomUUID()}"
        val marker = File(app.filesDir, "linux/data/workspace/$markerName")
        val task = add(3, JSONObject().put("type", "shell").put("command", "printf STARTED > /workspace/$markerName; (sleep 12; printf LEAKED >> /workspace/$markerName) & wait"), timeout = 8)
        val id = task.getString("id")
        try {
            waitFor(id, "running")
            val until = System.currentTimeMillis() + 7000
            while (!marker.exists() && System.currentTimeMillis() < until) Thread.sleep(100)
            assertEquals("STARTED", marker.readText())
            val failed = waitFor(id, "failed")
            assertTrue(failed.toString(), failed.getString("error").contains("timeout"))
            Thread.sleep(13000)
            assertEquals("STARTED", marker.readText())
        } finally { remove(id); marker.delete() }
    }

    @Test
    fun cancelledRunningTaskDoesNotCompleteLater() {
        access()
        val markerName = "schedule-cancel-${UUID.randomUUID()}"
        val marker = File(app.filesDir, "linux/data/workspace/$markerName")
        val task = add(3, JSONObject().put("type", "shell").put("command", "printf STARTED > /workspace/$markerName; sleep 5; printf SHOULD_NOT_FINISH >> /workspace/$markerName"))
        val id = task.getString("id")
        try {
            waitFor(id, "running")
            val until = System.currentTimeMillis() + 10000
            while (!marker.exists() && System.currentTimeMillis() < until) Thread.sleep(100)
            assertEquals("STARTED", marker.readText())
            command(JSONObject().put("operation", "cancel").put("id", id))
            Thread.sleep(6500)
            assertEquals("cancelled", requireNotNull(task(id)).getJSONObject("lastRun").getString("status"))
            assertEquals("STARTED", marker.readText())
            remove(id)
            Thread.sleep(500)
            assertEquals(null, task(id))
        } finally { remove(id); marker.delete() }
    }

    @Test
    fun cancellingPiStopsItsRunningShellTool() {
        access()
        val markerName = "schedule-pi-cancel-${UUID.randomUUID()}"
        val marker = File(app.filesDir, "linux/data/workspace/$markerName")
        val command = "printf STARTED > /workspace/$markerName; sleep 10; printf SHOULD_NOT_FINISH >> /workspace/$markerName"
        val scheduled = add(3, JSONObject().put("type", "pi").put("prompt", "Use the shell tool to run exactly this command. $command"), timeout = 90)
        val id = scheduled.getString("id")
        try {
            val until = System.currentTimeMillis() + 60000
            while (!marker.exists() && System.currentTimeMillis() < until) {
                val run = task(id)?.optJSONObject("lastRun")
                assertFalse(run.toString(), run?.optString("status") in listOf("completed", "failed"))
                Thread.sleep(100)
            }
            assertEquals("STARTED", marker.readText())
            command(JSONObject().put("operation", "cancel").put("id", id))
            Thread.sleep(12000)
            assertEquals("STARTED", marker.readText())
            assertEquals("cancelled", requireNotNull(task(id)).getJSONObject("lastRun").getString("status"))
        } finally { remove(id); marker.delete() }
    }

    @Test
    fun recurringAlarmSkipsOverlappingRunAndKeepsNextOccurrence() {
        access()
        val markerName = "schedule-cron-${UUID.randomUUID()}"
        val marker = File(app.filesDir, "linux/data/workspace/$markerName")
        val scheduled = command(JSONObject().put("operation", "add").put("name", markerName)
            .put("cron", "* * * * *").put("timezone", "UTC").put("cwd", "/workspace").put("timeoutSeconds", 120)
            .put("action", JSONObject().put("type", "shell").put("command", "printf START >> /workspace/$markerName; sleep 70; printf END >> /workspace/$markerName"))).getJSONObject("task")
        val id = scheduled.getString("id")
        try {
            val first = waitFor(id, "running")
            val next = requireNotNull(task(id)).getString("nextRunAt")
            val until = Instant.parse(next).toEpochMilli() + 15000
            while (System.currentTimeMillis() < until && requireNotNull(task(id)).getString("nextRunAt") == next) Thread.sleep(100)
            val active = requireNotNull(task(id))
            assertTrue("The next cron alarm was not delivered", Instant.parse(active.getString("nextRunAt")) > Instant.parse(next))
            assertEquals(first.getString("id"), active.getJSONObject("lastRun").getString("id"))
            assertEquals("running", active.getJSONObject("lastRun").getString("status"))
            waitFor(id, "completed", 30000)
            assertEquals("STARTEND", marker.readText())
            assertEquals("scheduled", requireNotNull(task(id)).getString("status"))
        } finally { remove(id); marker.delete() }
    }

    @Test
    fun earlyDeliveryKeepsTheScheduledOccurrence() {
        access()
        val scheduled = add(5, JSONObject().put("type", "shell").put("command", "printf EARLY_DELIVERY_OK"))
        val id = scheduled.getString("id")
        try {
            val delivery = Intent(app, com.zoffl.mybot.schedule.ScheduleReceiver::class.java)
                .setAction("com.zoffl.mybot.SCHEDULE_DUE").setData(Uri.parse("mybot-schedule:$id"))
            val pending = PendingIntent.getBroadcast(app, 0, delivery, PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE)
            app.getSystemService(AlarmManager::class.java).cancel(requireNotNull(pending))
            app.startForegroundService(Intent(app, com.zoffl.mybot.schedule.ScheduleService::class.java)
                .putExtra("id", id).putExtra("generation", scheduled.getString("generation")).putExtra("due", scheduled.getString("nextRunAt")))
            assertEquals("EARLY_DELIVERY_OK", waitFor(id, "completed").getString("output"))
        } finally { remove(id) }
    }

    @Test
    fun restoreRunsOverdueOneShotOnlyOnce() {
        access()
        val markerName = "schedule-restore-${UUID.randomUUID()}"
        val marker = File(app.filesDir, "linux/data/workspace/$markerName")
        val scheduled = add(4, JSONObject().put("type", "shell").put("command", "printf RESTORED >> /workspace/$markerName"), markerName)
        val id = scheduled.getString("id")
        try {
            val intent = Intent(app, com.zoffl.mybot.schedule.ScheduleReceiver::class.java)
                .setAction("com.zoffl.mybot.SCHEDULE_DUE").setData(Uri.parse("mybot-schedule:$id"))
            val pending = PendingIntent.getBroadcast(app, 0, intent, PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE)
            requireNotNull(pending)
            app.getSystemService(AlarmManager::class.java).cancel(pending)
            Thread.sleep(5000)
            assertFalse(marker.exists())
            schedules.restore()
            schedules.restore()
            waitFor(id, "completed")
            schedules.restore()
            Thread.sleep(500)
            assertEquals("RESTORED", marker.readText())
        } finally { remove(id); marker.delete() }
    }

    @Test
    fun intentExtrasPreserveAndroidTypes() {
        val intent = ScheduleTasks.parseIntent(Json.parseToJsonElement(JSONObject().put("action", "com.zoffl.mybot.TEST")
            .put("extras", JSONObject().put("small", 42).put("large", 5000000000L).put("text", "hello").put("flag", true).put("fraction", 1.5)).toString()).jsonObject)
        assertEquals(42, intent.getIntExtra("small", -1))
        assertEquals(5000000000L, intent.getLongExtra("large", -1))
        assertEquals("hello", intent.getStringExtra("text"))
        assertTrue(intent.getBooleanExtra("flag", false))
        assertEquals(1.5, intent.getDoubleExtra("fraction", -1.0), 0.0)
    }

    private fun shell(command: String): String = instrumentation.getUiAutomation(android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        .executeShellCommand(command).use { descriptor -> android.os.ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().readText().trim() }

    @Test
    fun activitiesLaunchAutomaticallyFromBackground() = runBlocking {
        access()
        val previousServices = shell("settings get secure enabled_accessibility_services")
        val previousEnabled = shell("settings get secure accessibility_enabled")
        var id: String? = null
        try {
            shell("settings delete secure enabled_accessibility_services")
            shell("settings put secure accessibility_enabled 0")
            com.zoffl.mybot.device.DeviceControl.start(app)
            val port = InstrumentationRegistry.getArguments().getString("adbPort", "5555").toInt()
            supervisorScope {
                var authorized = false
                val connection = async(Dispatchers.IO) { com.zoffl.mybot.device.HiddenApps.connect(port) }
                val automation = instrumentation.getUiAutomation(android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
                while (!connection.isCompleted) {
                    val allow = automation.rootInActiveWindow?.findAccessibilityNodeInfosByText("Allow")
                        ?.firstOrNull { it.isClickable && it.text?.toString() == "Allow" }
                    if (allow?.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK) == true) authorized = true
                    delay(100)
                }
                try { connection.await() } catch (error: Exception) {
                    if (!authorized) throw error
                    com.zoffl.mybot.device.HiddenApps.connect(port)
                }
            }
            val settings = shell("cmd package resolve-activity --brief -a android.settings.SETTINGS").lineSequence().last()
            assertTrue(settings, settings.contains('/'))
            shell("input keyevent KEYCODE_HOME")
            val task = add(3, JSONObject().put("type", "intent").put("intent", JSONObject().put("component", settings)))
            id = task.getString("id")
            waitFor(id, "dispatched")
            val until = System.currentTimeMillis() + 10000
            var activities = ""
            while (System.currentTimeMillis() < until) {
                activities = shell("dumpsys activity activities")
                if (activities.lineSequence().any { it.contains("topResumedActivity=") && it.contains(settings.substringBefore('/')) }) break
                Thread.sleep(100)
            }
            assertTrue(activities, activities.lineSequence().any { it.contains("topResumedActivity=") && it.contains(settings.substringBefore('/')) })
            assertFalse(app.getSystemService(android.app.NotificationManager::class.java).activeNotifications.any { it.id == id.hashCode() })
        } finally {
            id?.let(::remove)
            com.zoffl.mybot.device.HiddenApps.disconnect()
            shell("settings put secure enabled_accessibility_services $previousServices")
            shell("settings put secure accessibility_enabled $previousEnabled")
            shell("input keyevent KEYCODE_HOME")
        }
    }

    @Test
    fun activityReconnectPreservesTaskTimeoutWithoutNotification() {
        access()
        val previousServices = shell("settings get secure enabled_accessibility_services")
        val previousEnabled = shell("settings get secure accessibility_enabled")
        var id: String? = null
        try {
            shell("settings delete secure enabled_accessibility_services")
            shell("settings put secure accessibility_enabled 0")
            val until = System.currentTimeMillis() + 10000
            while (com.zoffl.mybot.device.DeviceControl.connected.value && System.currentTimeMillis() < until) Thread.sleep(100)
            assertFalse(com.zoffl.mybot.device.DeviceControl.connected.value)
            val task = add(3, JSONObject().put("type", "intent").put("intent", JSONObject().put("action", "android.settings.SETTINGS")), timeout = 1)
            id = task.getString("id")
            val run = waitFor(id, "failed")
            assertTrue(run.toString(), run.getString("error").contains("1 second timeout"))
            assertFalse(app.getSystemService(android.app.NotificationManager::class.java).activeNotifications.any { it.id == id.hashCode() })
        } finally {
            id?.let(::remove)
            shell("settings put secure enabled_accessibility_services $previousServices")
            shell("settings put secure accessibility_enabled $previousEnabled")
        }
    }

    @Test
    fun prepareActivityColdStart() {
        if (InstrumentationRegistry.getArguments().getString("scheduleActivityColdStart") != "true") return
        access()
        val settings = shell("cmd package resolve-activity --brief -a android.settings.SETTINGS").lineSequence().last()
        val task = add(25, JSONObject().put("type", "intent").put("intent", JSONObject().put("component", settings)), "Cold activity")
        File(app.filesDir, "schedule-activity-verification.json").writeText(task.toString())
    }

    @Test
    fun cleanupActivityColdStart() {
        if (InstrumentationRegistry.getArguments().getString("scheduleActivityColdStart") != "true") return
        val file = File(app.filesDir, "schedule-activity-verification.json")
        if (file.exists()) { remove(JSONObject(file.readText()).getString("id")); file.delete() }
    }

    @Test
    fun prepareColdStart() {
        if (InstrumentationRegistry.getArguments().getString("scheduleColdStart") != "true") return
        access()
        for (name in listOf("schedule-cold-shell", "schedule-cold-pi", "schedule-cold-cancelled", "schedule-cold-deleted")) File(app.filesDir, "linux/data/workspace/$name").delete()
        instrumentation.context.getSharedPreferences("schedule-probe", Context.MODE_PRIVATE).edit().clear().commit()
        val shell = add(25, JSONObject().put("type", "shell").put("command", "printf COLD_SHELL_OK > /workspace/schedule-cold-shell; printf COLD_SHELL_OK"), "Cold shell")
        val pi = add(45, JSONObject().put("type", "pi").put("prompt", "Run exactly this shell command and then reply COLD_PI_OK. printf COLD_PI_OK > /workspace/schedule-cold-pi"), "Cold Pi", 180)
        val receiver = "${instrumentation.context.packageName}/com.zoffl.mybot.ScheduleProbeReceiver"
        val broadcast = add(35, JSONObject().put("type", "intent").put("intent", JSONObject().put("mode", "broadcast")
            .put("component", receiver).put("action", "com.zoffl.mybot.SCHEDULE_PROBE")), "Cold broadcast")
        val cancelled = add(30, JSONObject().put("type", "shell").put("command", "printf BAD > /workspace/schedule-cold-cancelled"), "Cold cancelled")
        command(JSONObject().put("operation", "cancel").put("id", cancelled.getString("id")))
        val deleted = add(30, JSONObject().put("type", "shell").put("command", "printf BAD > /workspace/schedule-cold-deleted"), "Cold deleted")
        remove(deleted.getString("id"))
        File(app.filesDir, "schedule-verification.json").writeText(JSONObject().put("shell", shell).put("pi", pi).put("broadcast", broadcast)
            .put("cancelled", cancelled).put("deleted", deleted).put("testPackage", instrumentation.context.packageName).toString())
    }

    @Test
    fun cleanupColdStart() {
        if (InstrumentationRegistry.getArguments().getString("scheduleColdStart") != "true") return
        val verification = File(app.filesDir, "schedule-verification.json")
        if (verification.exists()) {
            val saved = JSONObject(verification.readText())
            for (name in listOf("shell", "pi", "broadcast", "cancelled", "deleted")) remove(saved.getJSONObject(name).getString("id"))
            verification.delete()
        }
        for (name in listOf("schedule-cold-shell", "schedule-cold-pi", "schedule-cold-cancelled", "schedule-cold-deleted")) File(app.filesDir, "linux/data/workspace/$name").delete()
        instrumentation.context.getSharedPreferences("schedule-probe", Context.MODE_PRIVATE).edit().clear().commit()
    }
}
