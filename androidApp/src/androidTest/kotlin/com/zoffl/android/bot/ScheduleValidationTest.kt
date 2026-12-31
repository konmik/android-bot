package com.zoffl.android.bot

import io.mockk.spyk
import io.mockk.every
import com.zoffl.android.bot.result.assertSuccess

import org.koin.mp.KoinPlatform

import android.app.AlarmManager
import android.app.Application
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.provider.Settings
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.di.sharedModule
import com.zoffl.android.bot.di.deviceModule
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.gateway.device.decodeDeviceRequest
import com.zoffl.android.bot.gateway.device.encodeDeviceResponse
import com.zoffl.android.bot.gateway.schedule.ScheduledTask
import com.zoffl.android.bot.gateway.schedule.ScheduledTaskStore
import com.zoffl.android.bot.handler.device.DeviceCommandHandler
import com.zoffl.android.bot.stateful.device.AndroidDeviceControl
import com.zoffl.android.bot.stateful.schedule.TaskReference
import com.zoffl.android.bot.util.Result
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Rule
import org.koin.android.ext.koin.androidContext
import org.koin.dsl.koinApplication
import kotlinx.coroutines.runBlocking

class ScheduleValidationTest {
    @get:Rule
    val exactAlarms = ExactAlarmAccessRule()

    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
    private val router get() = KoinPlatform.getKoin().get<DeviceCommandHandler>()
    private val deviceControl get() = KoinPlatform.getKoin().get<AndroidDeviceControl>()

    private fun command(args: JSONObject, requestId: String = UUID.randomUUID().toString()): JSONObject = runBlocking {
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

    private fun commandFailure(args: JSONObject): DeviceError = runBlocking {
        val owner = deviceControl.register(DisplayPolicy.VirtualOnly)
        try {
            val wire = JSONObject().put("id", UUID.randomUUID().toString()).put("owner", owner).put("command", "schedule").put("args", args).toString()
            when (val decoded = decodeDeviceRequest(wire)) {
                is Result.Failure -> decoded.error.error
                is Result.Success -> router.execute(decoded.value).assertFailure()
            }
        } finally {
            deviceControl.unregister(owner)
        }
    }

    private fun addRequest(): JSONObject = JSONObject()
        .put("operation", "add")
        .put("name", "schedule-validation-${UUID.randomUUID()}")
        .put("cwd", "/workspace")
        .put("at", Instant.now().plusSeconds(86400).toString())
        .put("action", JSONObject().put("type", "shell").put("command", "printf validation"))

    private fun remove(id: String) {
        command(JSONObject().put("operation", "delete").put("id", id))
    }

    private fun task(id: String): JSONObject? {
        val tasks = command(JSONObject().put("operation", "list")).getJSONArray("tasks")
        return (0 until tasks.length()).map { tasks.getJSONObject(it) }.firstOrNull { it.getString("id") == id }
    }

    private fun storedTask(reference: String): ScheduledTask = runBlocking {
        KoinPlatform.getKoin().get<ScheduledTaskStore>().load().assertSuccess()
    }.single { it.id == TaskReference.decode(reference) }

    @Test
    fun directoryAliasesAreStoredAsTheSameCanonicalPath() {
        for (cwd in listOf("/projects/calendar/", "/projects//calendar", "/projects///calendar//")) {
            val created = command(addRequest().put("cwd", cwd)).getJSONObject("task")
            val id = created.getString("id")
            try {
                assertEquals("/projects/calendar", created.getString("cwd"))
                assertEquals("/projects/calendar", requireNotNull(task(id)).getString("cwd"))
            } finally { remove(id) }
        }
        for (cwd in listOf("/projects//./calendar/", "/projects/calendar/../")) {
            val error = commandFailure(addRequest().put("cwd", cwd))
            assertEquals("invalid_arguments", error.code)
        }
    }

    @Test
    fun existingUnscopedIntentRecordsCannotDispatch() = runBlocking {
        for (mode in listOf("broadcast", "service")) {
            val spec = JSONObject().put("mode", mode).put("action", "com.zoffl.android.bot.OLD_RECORD").put("package", app.packageName)
            val error = commandFailure(addRequest().put("action", JSONObject().put("type", "intent").put("intent", spec)))
            assertEquals("Scheduled intents must launch an activity on a virtual display.", error.message)
        }
    }

    @Test
    fun scheduledBroadcastsAndServicesAreRejectedWithoutDelivery() {
        val directory = File(app.cacheDir, "schedule-dispatch-${UUID.randomUUID()}").apply { mkdirs() }
        val dispatched = mutableListOf<String>()
        val recording = spyk(app as Application).apply {
            every { filesDir } returns directory
            every { sendBroadcast(any()) } answers { dispatched += "broadcast" }
            every { startService(any()) } answers { dispatched += "service"; ComponentName(packageName, "Fixture") }
            every { startForegroundService(any()) } answers { dispatched += "foreground-service"; ComponentName(packageName, "Fixture") }
        }
        val container = koinApplication {
            androidContext(recording)
            modules(sharedModule(), deviceModule())
        }
        try {
            val intent = Intent("com.zoffl.android.bot.SCHEDULE_PROBE")
            recording.sendBroadcast(intent)
            recording.startService(intent)
            recording.startForegroundService(intent)
            assertEquals(listOf("broadcast", "service", "foreground-service"), dispatched)
            dispatched.clear()
            val isolated = container.koin.get<DeviceCommandHandler>()
            val isolatedDevice = container.koin.get<AndroidDeviceControl>()
            val owner = isolatedDevice.register(DisplayPolicy.VirtualOnly)
            try {
                for (mode in listOf("broadcast", "service")) {
                    val spec = JSONObject().put("mode", mode).put("package", app.packageName).put("action", intent.action)
                    val args = addRequest().put("action", JSONObject().put("type", "intent").put("intent", spec))
                    val error = runBlocking {
                        val wire = JSONObject().put("id", UUID.randomUUID().toString()).put("owner", owner)
                            .put("command", "schedule").put("args", args).toString()
                        when (val decoded = decodeDeviceRequest(wire)) {
                            is Result.Failure -> decoded.error.error
                            is Result.Success -> isolated.execute(decoded.value).assertFailure()
                        }
                    }
                    assertEquals("policy_denied", error.code)
                    assertTrue(dispatched.isEmpty())
                }
            } finally {
                runBlocking { isolatedDevice.unregister(owner) }
            }
        } finally {
            container.close()
            directory.deleteRecursively()
        }
    }

    @Test
    fun statusAndListExposeAndroidPermissionState() {
        val status = command(JSONObject().put("operation", "status"))
        val exact = app.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()
        assertEquals(exact, status.getBoolean("exactAlarmsAllowed"))
        assertEquals(app.getSystemService(NotificationManager::class.java).areNotificationsEnabled(), status.getBoolean("notificationsAllowed"))
        val settings = status.getJSONObject("settingsIntent")
        assertEquals(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, settings.getString("action"))
        assertEquals("package:${app.packageName}", settings.getString("data"))
        val listed = command(JSONObject().put("operation", "list"))
        assertEquals(exact, listed.getBoolean("exactAlarmsAllowed"))
        assertTrue(listed.has("tasks"))
        listed.getJSONArray("tasks")
    }

    @Test
    fun invalidOperationsAndIdentifiersReturnArgumentErrors() {
        val invalid = listOf(
            JSONObject(),
            JSONObject().put("operation", "unsupported"),
            JSONObject().put("operation", 3),
            JSONObject().put("operation", JSONObject.NULL),
            JSONObject().put("operation", "cancel"),
            JSONObject().put("operation", "delete"),
            JSONObject().put("operation", "cancel").put("id", 1),
            JSONObject().put("operation", "delete").put("id", JSONArray())
        )
        for (request in invalid) {
            val error = commandFailure(request)
            assertEquals(request.toString(), "invalid_arguments", error.code)
        }
        val missing = TaskReference.encode(UUID.randomUUID().toString())
        for ((operation, key) in listOf("cancel" to "cancelled", "delete" to "deleted")) {
            val result = command(JSONObject().put("operation", operation).put("id", missing))
            assertTrue(result.getBoolean(key))
            assertEquals(missing, result.getString("id"))
            assertEquals(null, task(missing))
        }
    }

    @Test
    fun rejectsInvalidScheduleActionAndExecutionArguments() {
        assertTrue(app.getSystemService(AlarmManager::class.java).canScheduleExactAlarms())
        val invalid = mutableListOf<Pair<String, JSONObject>>()
        invalid += "missing cwd" to addRequest().apply { remove("cwd") }
        for (cwd in listOf("workspace", "/workspace/../root", "/workspace/./child", "/workspace\\child", "/etc", "/workspacex", "/" + "x".repeat(4096))) {
            invalid += "cwd $cwd" to addRequest().put("cwd", cwd)
        }
        invalid += "non-string cwd" to addRequest().put("cwd", 1)
        invalid += "missing schedule" to addRequest().apply { remove("at") }
        invalid += "conflicting schedule" to addRequest().put("cron", "* * * * *")
        invalid += "past timestamp" to addRequest().put("at", "2000-01-01T00:00:00Z")
        invalid += "timestamp without offset" to addRequest().put("at", "2100-01-01T00:00:00")
        invalid += "invalid timestamp" to addRequest().put("at", "tomorrow")
        invalid += "non-string timestamp" to addRequest().put("at", 1)
        invalid += "invalid timezone" to addRequest().apply { remove("at") }.put("cron", "* * * * *").put("timezone", "Invalid/Zone")
        invalid += "long cron" to addRequest().apply { remove("at") }.put("cron", "*".repeat(257))
        invalid += "invalid cron" to addRequest().apply { remove("at") }.put("cron", "not a cron")
        invalid += "missing action" to addRequest().apply { remove("action") }
        invalid += "non-object action" to addRequest().put("action", "shell")
        invalid += "unknown action" to addRequest().put("action", JSONObject().put("type", "unsupported"))
        for ((type, field) in listOf("shell" to "command", "pi" to "prompt")) {
            for (value in listOf("", " \n\t", "x".repeat(32769))) {
                invalid += "$type invalid content length ${value.length}" to addRequest().put("action", JSONObject().put("type", type).put(field, value))
            }
            invalid += "$type missing content" to addRequest().put("action", JSONObject().put("type", type))
        }
        for (timeout in listOf<Any>(0, -1, 3601, "invalid", JSONObject())) {
            invalid += "timeout $timeout" to addRequest().put("timeoutSeconds", timeout)
        }
        invalid += "long name" to addRequest().put("name", "x".repeat(257))
        invalid += "non-string name" to addRequest().put("name", true)
        val invalidIntents = listOf(
            JSONObject().put("mode", "unsupported"),
            JSONObject().put("mode", false),
            JSONObject().put("component", "invalid"),
            JSONObject().put("action", 1),
            JSONObject().put("extras", JSONObject().put("nested", JSONObject())),
            JSONObject().put("extras", JSONObject().put("array", JSONArray())),
            JSONObject().put("categories", JSONObject())
        )
        for (intent in invalidIntents) {
            invalid += "intent $intent" to addRequest().put("action", JSONObject().put("type", "intent").put("intent", intent))
        }
        for ((label, request) in invalid) {
            val before = command(JSONObject().put("operation", "list")).getJSONArray("tasks").let { tasks ->
                (0 until tasks.length()).map { tasks.getJSONObject(it).getString("id") }.toSet()
            }
            val error = commandFailure(request)
            val after = command(JSONObject().put("operation", "list")).getJSONArray("tasks").let { tasks ->
                (0 until tasks.length()).map { tasks.getJSONObject(it).getString("id") }.toSet()
            }
            try {
                assertEquals(label, "invalid_arguments", error.code)
                assertFalse(label, error.message.isNullOrBlank())
                assertEquals("$label must not add or remove tasks", before, after)
            } finally {
                (after - before).forEach(::remove)
            }
        }
    }

    @Test
    fun requestRetriesReturnOriginalTaskWithoutAddingOrRevalidating() {
        assertTrue(app.getSystemService(AlarmManager::class.java).canScheduleExactAlarms())
        val requestId = UUID.randomUUID().toString()
        val request = addRequest()
        val created = command(request, requestId).getJSONObject("task")
        val id = created.getString("id")
        try {
            val stored = storedTask(id)
            val retry = command(JSONObject().put("operation", "add"), requestId).getJSONObject("task")
            assertEquals(created.toString(), retry.toString())
            val listed = command(JSONObject().put("operation", "list")).getJSONArray("tasks")
            assertEquals(1, (0 until listed.length()).count { listed.getJSONObject(it).getString("id") == id })
            assertEquals(300L, created.getLong("timeoutSeconds"))
            assertEquals(request.getString("name"), created.getString("name"))
            assertEquals(request.getString("at"), created.getString("nextRunAt"))
            assertEquals("scheduled", created.getString("status"))
            command(JSONObject().put("operation", "cancel").put("id", id))
            val cancelled = requireNotNull(task(id))
            assertEquals("cancelled", cancelled.getString("status"))
            assertTrue(!cancelled.has("nextRunAt") || cancelled.isNull("nextRunAt"))
            assertNotEquals(stored.generation, storedTask(id).generation)
            assertEquals("cancelled", command(request, requestId).getJSONObject("task").getString("status"))
            remove(id)
            assertEquals(null, task(id))
        } finally {
            remove(id)
        }
    }

    @Test
    fun acceptsSupportedRootsActionsAndScheduleDefaults() {
        assertTrue(app.getSystemService(AlarmManager::class.java).canScheduleExactAlarms())
        val created = mutableListOf<String>()
        try {
            for (cwd in listOf("/workspace", "/workspace/child", "/projects", "/projects/child", "/root", "/root/child", "/tmp", "/tmp/child")) {
                val request = addRequest().put("cwd", cwd).put("timeoutSeconds", if (cwd.endsWith("child")) 3600 else 1)
                val result = command(request).getJSONObject("task")
                created += result.getString("id")
                val stored = requireNotNull(task(result.getString("id")))
                assertEquals(cwd, stored.getString("cwd"))
                assertEquals(request.getLong("timeoutSeconds"), stored.getLong("timeoutSeconds"))
            }
            val piRequest = addRequest().put("action", JSONObject().put("type", "pi").put("prompt", "Read this scheduled prompt"))
                .put("name", "n".repeat(256))
            val pi = command(piRequest).getJSONObject("task")
            created += pi.getString("id")
            assertEquals("Read this scheduled prompt", pi.getJSONObject("action").getString("prompt"))
            assertEquals(256, pi.getString("name").length)
            for (timezone in listOf<String?>(null, "UTC")) {
                val request = addRequest().apply { remove("at"); remove("name") }.put("cron", "0 0 * * *")
                if (timezone != null) request.put("timezone", timezone)
                val result = command(request).getJSONObject("task")
                created += result.getString("id")
                val schedule = result.getJSONObject("schedule")
                assertEquals("cron", schedule.getString("type"))
                assertEquals("0 0 * * *", schedule.getString("cron"))
                assertEquals(timezone ?: ZoneId.systemDefault().id, schedule.getString("timezone"))
                assertTrue(Instant.parse(result.getString("nextRunAt")) > Instant.now())
            }
            for (mode in listOf("activity")) {
                val intent = JSONObject().put("mode", mode).put("action", "com.zoffl.android.bot.VALIDATION")
                    .put("package", app.packageName).put("component", "${app.packageName}/.MainActivity")
                    .put("data", "content://validation/item").put("type", "text/plain")
                    .put("categories", JSONArray().put("android.intent.category.DEFAULT"))
                    .put("extras", JSONObject().put("nullable", JSONObject.NULL).put("value", "test"))
                val result = command(addRequest().put("action", JSONObject().put("type", "intent").put("intent", intent))).getJSONObject("task")
                created += result.getString("id")
                val stored = requireNotNull(task(result.getString("id"))).getJSONObject("action").getJSONObject("intent")
                assertEquals(mode, stored.getString("mode"))
                assertEquals("text/plain", stored.getString("type"))
                assertTrue(stored.getJSONObject("extras").isNull("nullable"))
            }
        } finally {
            created.forEach(::remove)
        }
    }
}
