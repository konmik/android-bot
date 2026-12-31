package com.zoffl.android.bot

import com.zoffl.android.bot.result.assertSuccess

import org.koin.mp.KoinPlatform

import android.app.Application
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.android.bot.stateful.device.AdbConnectionState
import com.zoffl.android.bot.gateway.device.ControlStep
import com.zoffl.android.bot.gateway.device.DeviceSocketRetentionId
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.gateway.device.IntentExtraValue
import com.zoffl.android.bot.gateway.device.IncomingDeviceOperation
import com.zoffl.android.bot.gateway.device.decodeDeviceRequest
import com.zoffl.android.bot.gateway.device.encodeDeviceResponse
import com.zoffl.android.bot.gateway.schedule.ScheduledTask
import com.zoffl.android.bot.gateway.schedule.ScheduledTaskStore
import com.zoffl.android.bot.handler.device.DeviceCommandHandler
import com.zoffl.android.bot.stateful.device.AndroidDeviceControl
import com.zoffl.android.bot.stateful.projects.ProjectSessionRegistry
import com.zoffl.android.bot.stateful.schedule.ScheduleTasks
import com.zoffl.android.bot.stateful.schedule.TaskReference
import java.io.File
import java.time.Instant
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Rule
import androidx.test.filters.LargeTest
import android.app.UiAutomation
import android.os.ParcelFileDescriptor
import android.app.NotificationManager

class ScheduleTest {
    @get:Rule
    val helperCoverage = HiddenHelperCoverageRule("activitiesLaunchOnAVirtualDisplayFromBackground")

    @get:Rule
    val exactAlarms = ExactAlarmAccessRule()

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext.applicationContext as Application
    private val schedules get() = KoinPlatform.getKoin().get<ScheduleTasks>()
    private val router get() = KoinPlatform.getKoin().get<DeviceCommandHandler>()
    private val deviceControl get() = KoinPlatform.getKoin().get<AndroidDeviceControl>()
    private fun command(args: JSONObject, requestId: String = UUID.randomUUID().toString()): JSONObject = runBlocking {
        KoinPlatform.getKoin().get<ProjectSessionRegistry>().activate().assertSuccess()
        val owner = deviceControl.register(DisplayPolicy.VirtualOnly)
        try {
            val wire = JSONObject().put("id", requestId).put("owner", owner).put("command", "schedule").put("args", args).toString()
            val request = decodeDeviceRequest(wire).assertSuccess()
            val response = JSONObject(encodeDeviceResponse(requestId, router.execute(request)))
            assertTrue(response.toString(), response.getBoolean("ok"))
            response.getJSONObject("result")
        } finally {
            deviceControl.unregister(owner)
        }
    }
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
    private fun storedTask(reference: String): ScheduledTask = runBlocking {
        KoinPlatform.getKoin().get<ScheduledTaskStore>().load().assertSuccess()
    }.single { it.id == TaskReference.decode(reference) }

    private fun access() {
        assertTrue("Exact alarm access is required for schedule tests", app.getSystemService(AlarmManager::class.java).canScheduleExactAlarms())
    }

    private fun prepareShellRuntime() {
        val task = add(1, JSONObject().put("type", "shell").put("command", "true"), timeout = 120)
        val id = task.getString("id")
        try { waitFor(id, "completed", 150000) } finally { remove(id) }
    }

    @Test
    fun listsCancelsAndDeletesWithoutAccessibility() {
        access()
        val task = add(600, JSONObject().put("type", "shell").put("command", "printf SHOULD_NOT_RUN"))
        val id = task.getString("id")
        try {
            assertTrue(id.matches(Regex("[A-Za-z0-9_-]{22}")))
            assertFalse(task.has("generation"))
            assertFalse(task.has("requestId"))
            assertEquals(storedTask(id).id, TaskReference.decode(id))
            assertEquals("scheduled", requireNotNull(task(id)).getString("status"))
            repeat(2) { assertTrue(command(JSONObject().put("operation", "cancel").put("id", id)).getBoolean("cancelled")) }
            assertEquals("cancelled", requireNotNull(task(id)).getString("status"))
            repeat(2) { assertTrue(command(JSONObject().put("operation", "delete").put("id", id)).getBoolean("deleted")) }
            assertEquals(null, task(id))
        } finally { remove(id) }
    }

    @Test
    @LargeTest
    fun shellRunsAndBoundsOutput() {
        access()
        val task = add(3, JSONObject().put("type", "shell").put("command", "printf SHELL_STARTED; head -c 20000 /dev/zero | tr '\\0' x; printf SHELL_DONE"))
        val id = task.getString("id")
        try {
            val run = waitFor(id, "completed")
            val output = run.getString("output")
            assertTrue(output, output.endsWith("SHELL_DONE"))
            assertTrue(output.length <= 16384)
            val stored = storedTask(id)
            val runId = stored.lastRun!!.id
            val replay = Intent(app, ScheduleService::class.java)
                .putExtra("id", stored.id).putExtra("generation", stored.generation).putExtra("due", task.getString("nextRunAt"))
            repeat(8) {
                app.startForegroundService(replay)
                Thread.sleep(25)
            }
            Thread.sleep(12000)
            assertEquals(runId, storedTask(id).lastRun!!.id)
        } finally { remove(id) }
    }

    @Test
    @LargeTest
    fun bundledCliListsCreatesCancelsAndDeletesTasks() {
        access()
        val path = "/tmp/schedule-cli-${UUID.randomUUID()}.json"
        val at = Instant.now().plusSeconds(600)
        val script = """
            set -eu
            schedule=/opt/com.zoffl.android.bot/.agents/skills/schedule/scripts/schedule.mjs
            id=''
            trap 'if [ -n "${'$'}id" ]; then "${'$'}schedule" delete "${'$'}id" >/dev/null; fi; rm -f "$path"' EXIT
            "${'$'}schedule" status | jq -e '.ok and .result.exactAlarmsAllowed'
            "${'$'}schedule" list | jq -e '.ok and (.result.tasks | type == "array")'
            "${'$'}schedule" add --at '$at' --shell 'printf SHOULD_NOT_RUN' > '$path'
            jq -e '.ok' '$path'
            id=${'$'}(jq -r '.result.task.id' '$path')
            "${'$'}schedule" cancel "${'$'}id" | jq -e '.ok and .result.cancelled'
            "${'$'}schedule" delete "${'$'}id" | jq -e '.ok and .result.deleted'
            printf SCHEDULE_CLI_OK
        """.trimIndent()
        val scheduled = add(3, JSONObject().put("type", "shell").put("command", script))
        val id = scheduled.getString("id")
        try {
            assertTrue(waitFor(id, "completed").getString("output").endsWith("SCHEDULE_CLI_OK"))
        } finally { remove(id) }
    }

    @Test
    @LargeTest
    fun timeoutKillsShellChildren() {
        access()
        prepareShellRuntime()
        val markerName = "schedule-timeout-${UUID.randomUUID()}"
        val marker = File(app.filesDir, "linux/data/workspace/$markerName")
        val task = add(3, JSONObject().put("type", "shell").put("command", "printf STARTED > /workspace/$markerName; (sleep 12; printf LEAKED >> /workspace/$markerName) & wait"), timeout = 8)
        val id = task.getString("id")
        try {
            waitFor(id, "running")
            val until = System.currentTimeMillis() + 7000
            while ((!marker.exists() || marker.readText() != "STARTED") && System.currentTimeMillis() < until) Thread.sleep(100)
            assertEquals("STARTED", marker.readText())
            val failed = waitFor(id, "failed")
            assertTrue(failed.toString(), failed.getString("error").contains("timeout"))
            Thread.sleep(13000)
            assertEquals("STARTED", marker.readText())
        } finally { remove(id); marker.delete() }
    }

    @Test
    @LargeTest
    fun cancelledRunningTaskDoesNotCompleteLater() {
        access()
        prepareShellRuntime()
        val markerName = "schedule-cancel-${UUID.randomUUID()}"
        val marker = File(app.filesDir, "linux/data/workspace/$markerName")
        val task = add(3, JSONObject().put("type", "shell").put("command", "printf STARTED > /workspace/$markerName; sleep 5; printf SHOULD_NOT_FINISH >> /workspace/$markerName"))
        val id = task.getString("id")
        try {
            waitFor(id, "running")
            val until = System.currentTimeMillis() + 10000
            while ((!marker.exists() || marker.readText() != "STARTED") && System.currentTimeMillis() < until) Thread.sleep(100)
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
    @LargeTest
    fun recurringAlarmSkipsOverlappingRunAndKeepsNextOccurrence() {
        access()
        val markerName = "schedule-cron-${UUID.randomUUID()}"
        val marker = File(app.filesDir, "linux/data/workspace/$markerName")
        val scheduled = command(JSONObject().put("operation", "add").put("name", markerName)
            .put("cron", "* * * * *").put("timezone", "UTC").put("cwd", "/workspace").put("timeoutSeconds", 120)
            .put("action", JSONObject().put("type", "shell").put("command", "printf START >> /workspace/$markerName; sleep 70; printf END >> /workspace/$markerName"))).getJSONObject("task")
        val id = scheduled.getString("id")
        try {
            waitFor(id, "running")
            val first = storedTask(id).lastRun!!
            val next = requireNotNull(task(id)).getString("nextRunAt")
            val until = Instant.parse(next).toEpochMilli() + 15000
            while (System.currentTimeMillis() < until && requireNotNull(task(id)).getString("nextRunAt") == next) Thread.sleep(100)
            val active = requireNotNull(task(id))
            assertTrue("The next cron alarm was not delivered", Instant.parse(active.getString("nextRunAt")) > Instant.parse(next))
            assertEquals(first.id, storedTask(id).lastRun!!.id)
            assertEquals("running", active.getJSONObject("lastRun").getString("status"))
            waitFor(id, "completed", 30000)
            assertEquals("STARTEND", marker.readText())
            assertEquals("scheduled", requireNotNull(task(id)).getString("status"))
        } finally { remove(id); marker.delete() }
    }

    @Test
    @LargeTest
    fun earlyDeliveryKeepsTheScheduledOccurrence() {
        access()
        val scheduled = add(5, JSONObject().put("type", "shell").put("command", "printf EARLY_DELIVERY_OK"))
        val id = scheduled.getString("id")
        try {
            val stored = storedTask(id)
            val delivery = Intent(app, SystemEventReceiver::class.java)
                .setAction("com.zoffl.android.bot.SCHEDULE_DUE").setData(Uri.parse("com.zoffl.android.bot.schedule:${stored.id}"))
            val pending = PendingIntent.getBroadcast(app, 0, delivery, PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE)
            app.getSystemService(AlarmManager::class.java).cancel(requireNotNull(pending))
            app.startForegroundService(Intent(app, ScheduleService::class.java)
                .putExtra("id", stored.id).putExtra("generation", stored.generation).putExtra("due", scheduled.getString("nextRunAt")))
            assertEquals("EARLY_DELIVERY_OK", waitFor(id, "completed").getString("output"))
        } finally { remove(id) }
    }

    @Test
    @LargeTest
    fun restoreRunsOverdueOneShotOnlyOnce() {
        access()
        val markerName = "schedule-restore-${UUID.randomUUID()}"
        val marker = File(app.filesDir, "linux/data/workspace/$markerName")
        val scheduled = add(4, JSONObject().put("type", "shell").put("command", "printf RESTORED >> /workspace/$markerName"), markerName)
        val id = scheduled.getString("id")
        try {
            val stored = storedTask(id)
            val intent = Intent(app, SystemEventReceiver::class.java)
                .setAction("com.zoffl.android.bot.SCHEDULE_DUE").setData(Uri.parse("com.zoffl.android.bot.schedule:${stored.id}"))
            val pending = PendingIntent.getBroadcast(app, 0, intent, PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE)
            requireNotNull(pending)
            app.getSystemService(AlarmManager::class.java).cancel(pending)
            Thread.sleep(5000)
            assertFalse(marker.exists())
            runBlocking { schedules.restore().assertSuccess() }
            runBlocking { schedules.restore().assertSuccess() }
            waitFor(id, "completed")
            runBlocking { schedules.restore().assertSuccess() }
            Thread.sleep(500)
            assertEquals("RESTORED", marker.readText())
        } finally { remove(id); marker.delete() }
    }

    @Test
    fun intentExtrasPreserveAndroidTypes() {
        val wire = JSONObject().put("id", "extras").put("owner", "owner").put("command", "intent").put("args",
            JSONObject().put("action", "com.zoffl.android.bot.TEST")
                .put("extras", JSONObject().put("small", 42).put("large", 5000000000L).put("text", "hello").put("flag", true).put("fraction", 1.5)),
        ).toString()
        val op = decodeDeviceRequest(wire).assertSuccess().operation as IncomingDeviceOperation.Control
        val spec = (op.step as ControlStep.LaunchIntent).spec
        assertEquals(IntentExtraValue.IntValue(42), spec.extras["small"])
        assertEquals(IntentExtraValue.LongValue(5000000000L), spec.extras["large"])
        assertEquals(IntentExtraValue.Text("hello"), spec.extras["text"])
        assertEquals(IntentExtraValue.Flag(true), spec.extras["flag"])
        assertEquals(IntentExtraValue.DoubleValue(1.5), spec.extras["fraction"])
    }

    private fun shell(command: String): String = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        .executeShellCommand(command).use { descriptor -> ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().readText().trim() }

    @Test
    @LargeTest
    fun activitiesLaunchOnAVirtualDisplayFromBackground() = runBlocking {
        access()
        val previousServices = shell("settings get secure enabled_accessibility_services")
        val previousEnabled = shell("settings get secure accessibility_enabled")
        var id: String? = null
        var socketRetention: DeviceSocketRetentionId? = null
        try {
            shell("settings delete secure enabled_accessibility_services")
            shell("settings put secure accessibility_enabled 0")
            socketRetention = testDeviceSocketGateway().retain().assertSuccess()
            val port = InstrumentationRegistry.getArguments().getString("adbPort", "5555").toInt()
            helperCoverage.connect(port, instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)).assertSuccess()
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
            val virtualSections = activities.split(Regex("(?m)^Display #" )).drop(1)
                .filter { it.substringBefore(' ').substringBefore('\n').trimEnd(':') != "0" }
            assertTrue(activities, virtualSections.any { it.contains(settings.substringBefore('/')) && it.contains("topResumedActivity=") })
            assertFalse(app.getSystemService(NotificationManager::class.java).activeNotifications.any { it.id == storedTask(id).id.hashCode() })
        } finally {
            id?.let(::remove)
            socketRetention?.let { testDeviceSocketGateway().release(it) }
            helperCoverage.disconnect().assertSuccess()
            shell("settings put secure enabled_accessibility_services $previousServices")
            shell("settings put secure accessibility_enabled $previousEnabled")
            shell("input keyevent KEYCODE_HOME")
        }
    }

    @Test
    @LargeTest
    fun activityReconnectDispatchesWithoutNotification() = runBlocking {
        access()
        val setup = testAdbSetup()
        setup.start()
        val previousWireless = shell("settings get global adb_wifi_enabled")
        val previousEnabled = setup.state.value.enabled
        var id: String? = null
        try {
            setup.disconnect().assertSuccess()
            assertFalse(testAdbConnection().state.value is AdbConnectionState.Connected)
            shell("settings put global adb_wifi_enabled 0")
            setup.enableAutoConnect().assertSuccess()
            val task = add(3, JSONObject().put("type", "intent").put("intent", JSONObject().put("action", "android.settings.SETTINGS")))
            id = task.getString("id")
            val run = waitFor(id, "dispatched")
            assertTrue(run.toString(), run.isNull("error"))
            assertTrue(testAdbConnection().state.value is AdbConnectionState.Connected)
            assertFalse(app.getSystemService(NotificationManager::class.java).activeNotifications.any { it.id == storedTask(id).id.hashCode() })
        } finally {
            try { id?.let(::remove) }
            finally {
                try { setup.disconnect().assertSuccess() }
                finally {
                    shell(if (previousWireless == "null") "settings delete global adb_wifi_enabled" else "settings put global adb_wifi_enabled $previousWireless")
                    if (previousEnabled) setup.enableAutoConnect().assertSuccess()
                }
            }
        }
    }

    @Test
    @LargeTest
    fun prepareActivityColdStart() {
        if (InstrumentationRegistry.getArguments().getString("scheduleActivityColdStart") != "true") return
        access()
        val settings = shell("cmd package resolve-activity --brief -a android.settings.SETTINGS").lineSequence().last()
        val task = add(25, JSONObject().put("type", "intent").put("intent", JSONObject().put("component", settings)), "Cold activity")
        File(app.filesDir, "schedule-activity-verification.json").writeText(task.toString())
    }

    @Test
    @LargeTest
    fun cleanupActivityColdStart() {
        if (InstrumentationRegistry.getArguments().getString("scheduleActivityColdStart") != "true") return
        val file = File(app.filesDir, "schedule-activity-verification.json")
        if (file.exists()) { remove(JSONObject(file.readText()).getString("id")); file.delete() }
    }

}
