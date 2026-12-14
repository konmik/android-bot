package com.zoffl.mybot.schedule

import com.zoffl.mybot.service.schedule.ScheduleService
import com.zoffl.mybot.service.schedule.ScheduledPromptRunner

import android.util.AtomicFile


import com.zoffl.mybot.fixtures.mockScheduledConversations
import com.zoffl.mybot.fixtures.mockScheduledProjects
import com.zoffl.mybot.stateful.chat.ConversationOrigin
import com.zoffl.mybot.stateful.projects.ProjectLock
import com.zoffl.mybot.stateful.projects.ProjectSession
import com.zoffl.mybot.stateful.projects.SessionLocation
import io.mockk.*
import android.app.Application
import android.app.Service
import android.content.Intent
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.gateway.runtime.LinuxProcesses
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.DeviceTestOwners
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import com.zoffl.mybot.stateful.schedule.TaskReference
import com.zoffl.mybot.stateful.schedule.TaskRun
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Before
import org.junit.After
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import android.provider.Settings
import com.zoffl.mybot.gateway.device.DeviceRequest
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.gateway.schedule.AndroidScheduleAlarms
import com.zoffl.mybot.gateway.schedule.ScheduleAccess
import com.zoffl.mybot.gateway.schedule.ScheduledTaskStore
import com.zoffl.mybot.service.device.DeviceCommandRouter
import com.zoffl.mybot.stateful.schedule.ScheduleTasks
import com.zoffl.mybot.util.map
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import com.zoffl.mybot.stateful.schedule.ScheduledTask
import com.zoffl.mybot.stateful.schedule.TaskAction
import com.zoffl.mybot.stateful.device.AndroidAdbSetup
import com.zoffl.mybot.stateful.schedule.TaskSchedule

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class, sdk = [34])
@OptIn(ExperimentalCoroutinesApi::class)
class ScheduleFailureBoundaryTest {
    @get:Rule val temporary = TemporaryFolder()

    @Before
    fun replaceAtomicFileWrites() {
        val rename = AtomicFile::class.java.getDeclaredMethod("rename", File::class.java, File::class.java)
            .apply { isAccessible = true }
        mockkStatic(AtomicFile::class)
        every { rename.invoke(null, any<File>(), any<File>()) } answers {
            Files.move(firstArg<File>().toPath(), secondArg<File>().toPath(), StandardCopyOption.REPLACE_EXISTING)
            null
        }
    }

    @After
    fun releaseAtomicFileMocks() {
        unmockkStatic(AtomicFile::class)
    }

    @Test
    fun compactReferencesSurviveReloadAndPreserveStoredIdentities() {
        val fixture = Fixture()
        val first = fixture.schedules()
        val created = fixture.add(first).assertSuccess().getValue("task").jsonObject
        val reference = created.getValue("id").jsonPrimitive.content
        assertTrue(reference.matches(Regex("[A-Za-z0-9_-]{22}")))
        val stored = fixture.task(first)
        assertEquals(stored.id, UUID.fromString(stored.id).toString())
        assertEquals(stored.id, TaskReference.decode(reference))
        assertEquals(created, fixture.add(first).assertSuccess().getValue("task"))
        val reopened = fixture.schedules()
        assertEquals(created, fixture.list(reopened).single())
        assertEquals(created, fixture.add(reopened).assertSuccess().getValue("task"))
        assertEquals(stored, fixture.task(reopened))
        repeat(2) {
            val cancelled = fixture.command(reopened, "cancel", buildJsonObject { put("operation", "cancel"); put("id", reference) }).assertSuccess()
            assertEquals(reference, cancelled.getValue("id").jsonPrimitive.content)
            assertEquals("cancelled", fixture.task(reopened).status)
            assertEquals(stored.id, fixture.task(reopened).id)
        }
        repeat(2) {
            fixture.command(reopened, "delete", buildJsonObject { put("operation", "delete"); put("id", reference) }).assertSuccess()
            assertTrue(fixture.list(reopened).isEmpty())
        }
    }

    @Test
    fun malformedReferencesCannotChangeStoredTasks() {
        val fixture = Fixture()
        val schedules = fixture.schedules()
        fixture.add(schedules).assertSuccess()
        val file = File(fixture.root, "scheduled-tasks.json")
        val before = file.readText()
        val id = fixture.task(schedules).id
        val reference = TaskReference.encode(id)
        val malformed = listOf("", id, reference.dropLast(1), reference + "=", " " + reference, "/".repeat(22), "A".repeat(21) + "B")
        for (operation in listOf("cancel", "delete")) for (value in malformed) {
            assertEquals("invalid_arguments", fixture.command(schedules, "invalid", buildJsonObject { put("operation", operation); put("id", value) }).assertFailure().code)
            assertEquals(before, file.readText())
        }
    }

    @Test
    fun taskHistoryProjectionOmitsInternalIdentities() {
        val fixture = Fixture()
        val schedules = fixture.schedules()
        fixture.add(schedules).assertSuccess()
        val original = fixture.task(schedules)
        val run = TaskRun(UUID.randomUUID().toString(), "2026-01-01T00:00:00Z", "2026-01-01T00:00:00Z",
            status = "completed", finishedAt = "2026-01-01T00:00:01Z", output = "result", error = "failure", sessionId = UUID.randomUUID().toString())
        val stored = original.copy(lastRun = run, priorRuns = listOf(run.copy(id = UUID.randomUUID().toString())))
        File(fixture.root, "scheduled-tasks.json").writeText(appJson.encodeToString(listOf(stored)))
        val reopened = fixture.schedules()
        val task = fixture.list(reopened).single().jsonObject
        assertEquals(setOf("id", "name", "schedule", "action", "cwd", "timeoutSeconds", "status", "nextRunAt", "lastRun", "priorRuns"), task.keys)
        val fields = setOf("due", "startedAt", "status", "finishedAt", "output", "error")
        assertEquals(fields, task.getValue("lastRun").jsonObject.keys)
        assertEquals(fields, task.getValue("priorRuns").jsonArray.single().jsonObject.keys)
        assertEquals("result", task.getValue("lastRun").jsonObject.getValue("output").jsonPrimitive.content)
        assertEquals(stored, fixture.task(reopened))
    }

    private inner class Fixture(val dispatcher: CoroutineDispatcher = StandardTestDispatcher()) {
        val root = temporary.newFolder()
        val app = spyk(RuntimeEnvironment.getApplication()) {
            every { filesDir } returns root
        }
        val control = DeviceTestOwners(dispatcher).deviceControl
        private val owner = control.register(DisplayPolicy.VirtualOnly)
        val launcher = mockk<LinuxProcesses>()
        var allowed = true
        var alarmFailure: String? = null
        var permissionFailure: RuntimeException? = null
        val armed = linkedMapOf<String, ScheduledTask>()
        private val alarms = mockk<AndroidScheduleAlarms> {
            every { currentTime() } answers { now }
            every { canSchedule() } answers { permissionFailure?.let { throw it }; allowed }
            every { access() } answers { ScheduleAccess(canSchedule(), true, Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, "package:${app.packageName}") }
            every { arm(any(), any()) } answers {
                val task = firstArg<ScheduledTask>()
                alarmFailure?.let { Result.Failure(it) } ?: run {
                    armed[task.id] = task
                Result.Success(Unit)
                }
            }
            every { cancel(any()) } answers {
                val task = firstArg<ScheduledTask>()
                alarmFailure?.let { Result.Failure(it) } ?: run {
                    armed.remove(task.id)
                Result.Success(Unit)
                }
            }
        }
        var now: Instant = Instant.parse("2026-01-01T00:00:00Z")
        var executions = 0
        var runPrompt: suspend () -> Result<String?, String> = { Result.Success(null) }
        private val location = SessionLocation("session", "/workspace", ConversationOrigin.OpenChat)
        private val session = mockk<ProjectSession>()

        fun schedules() = ScheduleTasks(ScheduledTaskStore(app), alarms)
        fun command(schedules: ScheduleTasks, requestId: String, args: JsonObject) = runBlocking {
            DeviceCommandRouter(
                mockk(), mockk(), mockk(), mockk(), schedules, alarms,
                mockScheduledConversations(location, session), control, mockk(),
            ).execute(DeviceRequest(requestId, owner, "schedule", args)).map { it.jsonObject }
        }
        fun runner(schedules: ScheduleTasks) = spyk(ScheduledPromptRunner(schedules, mockScheduledProjects(location), mockScheduledConversations(location, session))) {
            coEvery { run(session, any(), "Read calendar") } coAnswers {
                executions++
                runPrompt()
            }
        }
        fun add(schedules: ScheduleTasks, requestId: String = "request") = command(schedules, requestId, buildJsonObject {
            put("operation", "add"); put("cwd", "/workspace"); put("at", "2026-01-02T00:00:00Z")
            put("action", buildJsonObject { put("type", "pi"); put("prompt", "Read calendar") })
        })
        fun addIntent(schedules: ScheduleTasks) = command(schedules, "intent", buildJsonObject {
            put("operation", "add"); put("cwd", "/workspace"); put("at", "2026-01-02T00:00:00Z")
            put("timeoutSeconds", 1)
            put("action", buildJsonObject {
                put("type", "intent")
                put("intent", buildJsonObject { put("action", "android.settings.SETTINGS") })
            })
        })
        fun list(schedules: ScheduleTasks) = command(schedules, "list", buildJsonObject { put("operation", "list") })
            .assertSuccess().getValue("tasks").jsonArray
        fun task(schedules: ScheduleTasks): ScheduledTask = appJson.decodeFromString<List<ScheduledTask>>(File(root, "scheduled-tasks.json").readText()).single()
        fun alter(schedules: ScheduleTasks, operation: String, id: String) = command(schedules, operation, buildJsonObject {
            put("operation", operation); put("id", TaskReference.encode(id))
        })
    }

    private suspend fun TestScope.withService(
        setup: AndroidAdbSetup = mockk { coEvery { awaitConnection() } returns Result.Success(Unit) },
        action: suspend (Fixture, ScheduleTasks, ScheduleService) -> Unit,
    ) {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val fixture = Fixture(dispatcher)
        val schedules = fixture.schedules()
        val controller = ServiceController.of(
            ScheduleService(schedules, setup, fixture.runner(schedules), fixture.launcher, fixture.control, ProjectLock(), dispatcher),
            Intent(),
        )
        try {
            controller.create()
            action(fixture, schedules, controller.get())
        } finally {
            controller.destroy()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    private fun dueIntent(task: ScheduledTask) = Intent().putExtra("id", task.id)
        .putExtra("generation", task.generation).putExtra("due", task.nextRunAt)

    @Test
    fun incompleteServiceTriggersStopWithoutExecutingATask() = runTest {
        for (intent in listOf(null, Intent(), Intent().putExtra("id", "task"),
            Intent().putExtra("id", "task").putExtra("generation", "generation"))) {
            withService { fixture, _, service ->
                assertNull(service.onBind(Intent()))
                assertEquals(Service.START_NOT_STICKY, service.onStartCommand(intent, 0, 1))
                runCurrent()
                assertTrue(shadowOf(service).isStoppedBySelf)
                assertEquals(0, fixture.executions)
            }
        }
    }

    @Test
    fun serviceClaimFailureStopsWithoutExecutingOrChangingTheTask() = runTest {
        withService { fixture, schedules, service ->
            fixture.add(schedules).assertSuccess()
            val task = fixture.task(schedules)
            fixture.now = Instant.parse(checkNotNull(task.nextRunAt))
            val blocker = File(fixture.root, "scheduled-tasks.json.new").apply { if (exists()) check(delete()); check(mkdir()) }
            val child = File(blocker, "block").apply { writeText("Occupied temporary output") }
            try {
                service.onStartCommand(dueIntent(task), 0, 1)
                runCurrent()
                assertEquals(0, fixture.executions)
                assertEquals(task, fixture.task(schedules))
                assertTrue(shadowOf(service).isStoppedBySelf)
            } finally { check(child.delete()); check(blocker.delete()) }
        }
    }

    @Test
    fun incompleteDeliveryCannotStopAnEarlierAcceptedRun() = runTest {
        withService { fixture, schedules, service ->
            val completion = CompletableDeferred<Result<String?, String>>()
            fixture.runPrompt = { completion.await() }
            fixture.add(schedules).assertSuccess()
            val task = fixture.task(schedules)
            fixture.now = Instant.parse(checkNotNull(task.nextRunAt))
            service.onStartCommand(dueIntent(task), 0, 1)
            runCurrent()
            assertEquals("running", fixture.task(schedules).lastRun?.status)

            service.onStartCommand(Intent(), 0, 2)
            runCurrent()
            assertFalse(shadowOf(service).isStoppedBySelf)

            completion.complete(Result.Success("Done"))
            runCurrent()
            assertEquals("Done", fixture.task(schedules).lastRun?.output)
            assertTrue(shadowOf(service).isStoppedBySelf)
        }
    }

    @Test
    fun unexpectedTaskExceptionsAreRecordedAndTheServiceStops() = runTest {
        for (message in listOf(null, "Agent connection failed")) {
            withService { fixture, schedules, service ->
                fixture.runPrompt = { throw IllegalStateException(message) }
                fixture.add(schedules).assertSuccess()
                val task = fixture.task(schedules)
                fixture.now = Instant.parse(checkNotNull(task.nextRunAt))
                service.onStartCommand(dueIntent(task), 0, 1)
                runCurrent()
                val finished = fixture.task(schedules)
                assertEquals("failed", finished.lastRun?.status)
                assertEquals(message ?: "The task failed.", finished.lastRun?.error)
                assertEquals(1, fixture.executions)
                assertTrue(shadowOf(service).isStoppedBySelf)
            }
        }
    }

    @Test
    fun serviceTimeoutRecordsFailureAndReleasesTheService() = runTest {
        withService { fixture, schedules, service ->
            fixture.runPrompt = { awaitCancellation() }
            fixture.add(schedules).assertSuccess()
            val task = fixture.task(schedules)
            fixture.now = Instant.parse(checkNotNull(task.nextRunAt))
            service.onStartCommand(dueIntent(task), 0, 1)
            runCurrent()
            assertEquals("running", fixture.task(schedules).lastRun?.status)
            advanceTimeBy(task.timeoutSeconds * 1000)
            runCurrent()
            assertEquals("failed", fixture.task(schedules).lastRun?.status)
            assertEquals("The task exceeded its ${task.timeoutSeconds} second timeout.", fixture.task(schedules).lastRun?.error)
            assertTrue(shadowOf(service).isStoppedBySelf)
        }
    }

    @Test
    fun scheduledIntentConnectionWaitUsesTheTaskDeadline() = runTest {
        val setup = mockk<AndroidAdbSetup> { coEvery { awaitConnection() } coAnswers { awaitCancellation() } }
        withService(setup) { fixture, schedules, service ->
            fixture.addIntent(schedules).assertSuccess()
            val task = fixture.task(schedules)
            fixture.now = Instant.parse(checkNotNull(task.nextRunAt))
            service.onStartCommand(dueIntent(task), 0, 1)
            runCurrent()
            assertEquals("running", fixture.task(schedules).lastRun?.status)
            advanceTimeBy(1000)
            runCurrent()
            assertEquals("failed", fixture.task(schedules).lastRun?.status)
            assertEquals("The task exceeded its 1 second timeout.", fixture.task(schedules).lastRun?.error)
            coVerify(exactly = 1) { setup.awaitConnection() }
            assertTrue(shadowOf(service).isStoppedBySelf)
        }
    }

    @Test
    fun disabledDebuggingFailsScheduledIntentWithoutWaitingForTimeout() = runTest {
        val message = "Connect Android debugging in Settings to use device control."
        val setup = mockk<AndroidAdbSetup> { coEvery { awaitConnection() } returns Result.Failure(message) }
        withService(setup) { fixture, schedules, service ->
            fixture.addIntent(schedules).assertSuccess()
            val task = fixture.task(schedules)
            fixture.now = Instant.parse(checkNotNull(task.nextRunAt))
            service.onStartCommand(dueIntent(task), 0, 1)
            runCurrent()
            assertEquals("failed", fixture.task(schedules).lastRun?.status)
            assertEquals(message, fixture.task(schedules).lastRun?.error)
            assertTrue(shadowOf(service).isStoppedBySelf)
        }
    }

    @Test
    fun unavailableAlarmPermissionDoesNotCreateATaskAndCanBeRetried() {
        val fixture = Fixture()
        val schedules = fixture.schedules()
        fixture.allowed = false
        assertEquals("permission_required", fixture.add(schedules).assertFailure().code)
        assertTrue(fixture.list(schedules).isEmpty())
        assertTrue(fixture.armed.isEmpty())
        fixture.allowed = true
        fixture.add(schedules).assertSuccess()
        assertEquals(1, fixture.list(schedules).size)
        assertEquals(1, fixture.armed.size)
    }

    @Test
    fun aRejectedAlarmRollsBackTheTaskAndAllowsTheSameRequestToRetry() {
        val fixture = Fixture()
        val schedules = fixture.schedules()
        fixture.alarmFailure = "Alarm service unavailable"
        assertEquals("invalid_arguments", fixture.add(schedules).assertFailure().code)
        assertTrue(fixture.list(schedules).isEmpty())
        fixture.alarmFailure = null
        fixture.add(schedules).assertSuccess()
        assertEquals(1, fixture.list(schedules).size)
    }

    @Test
    fun aCancelFailurePublishesRevocationAndADeleteCanBeRetried() {
        val fixture = Fixture()
        val schedules = fixture.schedules()
        fixture.add(schedules).assertSuccess()
        val task = fixture.task(schedules)
        fixture.alarmFailure = "Alarm service unavailable"
        assertEquals("invalid_arguments", fixture.alter(schedules, "delete", task.id).assertFailure().code)
        assertEquals("cancelled", fixture.task(schedules).status)
        assertNull(fixture.task(schedules).nextRunAt)
        fixture.alarmFailure = null
        fixture.alter(schedules, "delete", task.id).assertSuccess()
        assertTrue(fixture.list(schedules).isEmpty())
        assertTrue(fixture.armed.isEmpty())
    }

    @Test
    fun anUnavailablePersistenceDirectoryDoesNotPublishAnAddedTask() {
        val fixture = Fixture()
        val schedules = fixture.schedules()
        fixture.root.listFiles().orEmpty().forEach { check(it.deleteRecursively()) }
        check(fixture.root.delete())
        fixture.root.writeText("blocked")
        try {
            assertEquals("invalid_arguments", fixture.add(schedules).assertFailure().code)
            assertTrue(fixture.list(schedules).isEmpty())
            assertTrue(fixture.armed.isEmpty())
        } finally {
            check(fixture.root.delete())
            check(fixture.root.mkdirs())
        }
        fixture.add(schedules).assertSuccess()
        assertEquals(1, fixture.list(schedules).size)
    }

    @Test
    fun nativeAlarmPermissionFailuresAreReportedAndDoNotPreventRetry() {
        val fixture = Fixture()
        val schedules = fixture.schedules()
        for (failure in listOf(SecurityException("Permission denied"), SecurityException())) {
            fixture.permissionFailure = failure
            assertEquals("invalid_arguments", fixture.add(schedules).assertFailure().code)
        }
        fixture.permissionFailure = null
        fixture.add(schedules).assertSuccess()
        schedules.restore().assertSuccess()
        fixture.permissionFailure = SecurityException()
        assertTrue(schedules.resume().assertFailure().isNotBlank())
        assertTrue(schedules.restore().assertFailure().isNotBlank())
        fixture.permissionFailure = null
        schedules.resume().assertSuccess()
        assertEquals(1, fixture.list(schedules).size)
    }

    @Test
    fun staleAndMissingDeliveriesCannotClaimAnOccurrence() {
        val fixture = Fixture()
        val schedules = fixture.schedules()
        fixture.add(schedules).assertSuccess()
        val task = fixture.task(schedules)
        val due = checkNotNull(task.nextRunAt)
        val job = Job()
        try {
            assertNull(schedules.claim("missing", task.generation, due, job).assertSuccess())
            assertNull(schedules.claim(task.id, "old-generation", due, job).assertSuccess())
            assertNull(schedules.claim(task.id, task.generation, "2026-01-03T00:00:00Z", job).assertSuccess())
            fixture.alter(schedules, "cancel", task.id).assertSuccess()
            assertNull(schedules.claim(task.id, task.generation, due, job).assertSuccess())
            assertEquals("cancelled", fixture.task(schedules).status)
            assertFalse(job.isCancelled)
        } finally { job.cancel() }
    }

    @Test
    fun typedScheduleFieldsRejectNonStringCronAndTimezoneWithoutAddingTasks() {
        val fixture = Fixture()
        val schedules = fixture.schedules()
        for (field in listOf("cron", "timezone")) {
            val args = buildJsonObject {
                put("operation", "add"); put("cwd", "/workspace"); put("cron", "* * * * *")
                put("action", buildJsonObject { put("type", "pi"); put("prompt", "Read calendar") })
                put(field, JsonPrimitive(3))
            }
            assertEquals("invalid_arguments", fixture.command(schedules, field, args).assertFailure().code)
            assertTrue(fixture.list(schedules).isEmpty())
        }
    }

    @Test
    fun aBackupOnlyTaskFileIsRecoveredBeforeListing() {
        val fixture = Fixture()
        val first = fixture.schedules()
        fixture.add(first).assertSuccess()
        val task = fixture.task(first)
        val file = File(fixture.root, "scheduled-tasks.json")
        check(file.delete())
        File(file.path + ".bak").writeText(appJson.encodeToString(listOf(task)))
        val recovered = fixture.schedules()
        assertEquals(task, fixture.task(recovered))
        assertTrue(file.isFile)
        assertFalse(File(file.path + ".bak").exists())
    }

    @Test
    fun corruptPersistedTasksAreNotOverwrittenByCommandsOrExecutionBookkeeping() = runTest {
        val fixture = Fixture()
        val file = File(fixture.root, "scheduled-tasks.json").apply { writeText("not-json") }
        val schedules = fixture.schedules()
        val error = fixture.add(schedules).assertFailure()
        assertEquals("schedule_failed", error.code)
        assertTrue(schedules.restore().assertFailure().isNotBlank())
        assertTrue(schedules.deleteForDirectory("/workspace").assertFailure().isNotBlank())
        val task = ScheduledTask("missing", schedule = TaskSchedule.At("2026-01-02T00:00:00Z"),
            action = TaskAction.Pi("Read calendar"), cwd = "/workspace", generation = "generation", requestId = "request")
        val job = Job()
        try {
            assertTrue(schedules.claim(task.id, task.generation, "2026-01-02T00:00:00Z", job).assertFailure().isNotBlank())
            assertTrue(schedules.finish(task, "completed").assertFailure().isNotBlank())
        } finally { job.cancel() }
        assertEquals("not-json", file.readText())
        assertTrue(fixture.armed.isEmpty())
    }

    @Test
    fun anEarlyDeliveryWithAnUnavailableAlarmCanBeRearmedAfterRecovery() {
        val fixture = Fixture()
        val schedules = fixture.schedules()
        fixture.add(schedules).assertSuccess()
        val task = fixture.task(schedules)
        val job = Job()
        try {
            fixture.alarmFailure = "Alarm service unavailable"
            assertEquals("Alarm service unavailable", schedules.claim(task.id, task.generation,
                checkNotNull(task.nextRunAt), job).assertFailure())
            assertTrue(schedules.restore().assertFailure().isNotBlank())
            fixture.alarmFailure = null
            assertNull(schedules.claim(task.id, task.generation, checkNotNull(task.nextRunAt), job).assertSuccess())
            schedules.restore().assertSuccess()
            assertEquals("scheduled", fixture.task(schedules).status)
            assertEquals(task.nextRunAt, fixture.armed.getValue(task.id).nextRunAt)
        } finally { job.cancel() }
    }

    @Test
    fun completionAfterCancellationOrDeletionCannotReviveTheTask() {
        val fixture = Fixture()
        val schedules = fixture.schedules()
        fixture.add(schedules).assertSuccess()
        val task = fixture.task(schedules)
        fixture.now = Instant.parse("2026-01-02T00:00:00Z")
        val job = Job()
        try {
            val claimed = checkNotNull(schedules.claim(task.id, task.generation, checkNotNull(task.nextRunAt), job).assertSuccess())
            fixture.alter(schedules, "cancel", task.id).assertSuccess()
            schedules.finish(claimed, "completed", "late output").assertSuccess()
            assertEquals("cancelled", fixture.task(schedules).status)
            assertEquals("cancelled", fixture.task(schedules).lastRun!!.status)
            fixture.alter(schedules, "delete", task.id).assertSuccess()
            schedules.finish(claimed, "completed", "late output").assertSuccess()
            assertTrue(fixture.list(schedules).isEmpty())
        } finally { job.cancel() }
    }

    @Test
    fun alarmFailureDuringClaimLeavesAFinishedOccurrence() {
        val fixture = Fixture()
        val schedules = fixture.schedules()
        fixture.add(schedules).assertSuccess()
        val task = fixture.task(schedules)
        val due = checkNotNull(task.nextRunAt)
        fixture.now = Instant.parse(due)
        fixture.alarmFailure = "Alarm unavailable"
        val job = Job()
        try {
            assertEquals("Alarm unavailable", schedules.claim(task.id, task.generation, due, job).assertFailure())
            val saved = fixture.task(schedules)
            assertEquals("failed", saved.status)
            assertEquals("failed", saved.lastRun?.status)
            assertEquals("Alarm unavailable", saved.lastRun?.error)
            assertNull(schedules.claim(task.id, task.generation, due, job).assertSuccess())
        } finally { job.cancel() }
    }

    @Test
    fun lateCompletionLeavesTheCurrentRunCancellableEvenIfAlarmCancellationFails() {
        val fixture = Fixture()
        val schedules = fixture.schedules()
        fixture.command(schedules, "recurring", buildJsonObject {
            put("operation", "add"); put("cwd", "/workspace"); put("cron", "* * * * *"); put("timezone", "UTC")
            put("action", buildJsonObject { put("type", "pi"); put("prompt", "Read calendar") })
        }).assertSuccess()
        val firstJob = Job()
        val nextJob = Job()
        try {
            val original = fixture.task(schedules)
            val due = checkNotNull(original.nextRunAt)
            fixture.now = Instant.parse(due)
            val first = checkNotNull(schedules.claim(original.id, original.generation, due, firstJob).assertSuccess())
            schedules.finish(first, "completed").assertSuccess()
            val nextDue = checkNotNull(first.nextRunAt)
            fixture.now = Instant.parse(nextDue)
            val next = checkNotNull(schedules.claim(first.id, first.generation, nextDue, nextJob).assertSuccess())
            schedules.finish(first, "completed", "late output").assertSuccess()
            assertEquals(next, fixture.task(schedules))
            assertTrue(nextJob.isActive)

            fixture.alarmFailure = "Alarm unavailable"
            fixture.alter(schedules, "cancel", next.id).assertFailure()
            assertTrue(nextJob.isCancelled)
            assertEquals("cancelled", fixture.task(schedules).lastRun?.status)
        } finally { firstJob.cancel(); nextJob.cancel() }
    }

    @Test
    fun overlappingCronDeliveryAdvancesTheAlarmWithoutStartingASecondRun() {
        val fixture = Fixture()
        val schedules = fixture.schedules()
        fixture.command(schedules, "recurring", buildJsonObject {
            put("operation", "add"); put("cwd", "/workspace"); put("cron", "* * * * *"); put("timezone", "UTC")
            put("action", buildJsonObject { put("type", "pi"); put("prompt", "Read calendar") })
        }).assertSuccess()
        val original = fixture.task(schedules)
        val firstJob = Job()
        val nextJob = Job()
        try {
            fixture.now = Instant.parse(checkNotNull(original.nextRunAt))
            val running = checkNotNull(schedules.claim(original.id, original.generation, checkNotNull(original.nextRunAt), firstJob).assertSuccess())
            fixture.now = Instant.parse(checkNotNull(running.nextRunAt))
            fixture.alarmFailure = "Alarm unavailable"
            assertEquals("Alarm unavailable", schedules.claim(running.id, running.generation, checkNotNull(running.nextRunAt), nextJob).assertFailure())
            val advanced = fixture.task(schedules)
            assertEquals(running.lastRun, advanced.lastRun)
            assertEquals("2026-01-01T00:03:00Z", advanced.nextRunAt)
            fixture.alarmFailure = null
            schedules.resume().assertSuccess()
            assertEquals(advanced.nextRunAt, fixture.armed.getValue(advanced.id).nextRunAt)
            fixture.now = Instant.parse(checkNotNull(advanced.nextRunAt))
            assertNull(schedules.claim(advanced.id, advanced.generation, checkNotNull(advanced.nextRunAt), nextJob).assertSuccess())
            val skipped = fixture.task(schedules)
            assertEquals(running.lastRun, skipped.lastRun)
            assertTrue(skipped.priorRuns.isEmpty())
            assertEquals("2026-01-01T00:04:00Z", skipped.nextRunAt)
            schedules.finish(running, "completed", "First result").assertSuccess()
            val completed = fixture.task(schedules)
            assertEquals("scheduled", completed.status)
            assertEquals("completed", completed.lastRun?.status)
            assertEquals("First result", completed.lastRun?.output)
            assertEquals(skipped.nextRunAt, completed.nextRunAt)
        } finally { firstJob.cancel(); nextJob.cancel() }
    }

    @Test
    fun failedClaimPersistenceKeepsTheOccurrenceAvailableForRetry() {
        val fixture = Fixture()
        val schedules = fixture.schedules()
        fixture.add(schedules).assertSuccess()
        val original = fixture.task(schedules)
        fixture.now = Instant.parse(checkNotNull(original.nextRunAt))
        val blocker = File(fixture.root, "scheduled-tasks.json.new").apply { if (exists()) check(delete()); check(mkdir()) }
        val child = File(blocker, "block").apply { writeText("Occupied temporary output") }
        val job = Job()
        try {
            assertTrue(schedules.claim(original.id, original.generation, checkNotNull(original.nextRunAt), job).assertFailure().isNotBlank())
            assertEquals(original, fixture.task(schedules))
            assertEquals(original.nextRunAt, fixture.armed.getValue(original.id).nextRunAt)
            check(child.delete()); check(blocker.delete())
            val claimed = checkNotNull(schedules.claim(original.id, original.generation, checkNotNull(original.nextRunAt), job).assertSuccess())
            assertEquals("running", claimed.status)
            assertEquals(1, fixture.list(schedules).size)
            schedules.finish(claimed, "completed", "Retried").assertSuccess()
            assertEquals("Retried", fixture.task(schedules).lastRun?.output)
        } finally { child.delete(); blocker.delete(); job.cancel() }
    }

    @Test
    fun failedCompletionPersistenceRetainsTheRunningResultForRetry() {
        val fixture = Fixture()
        val schedules = fixture.schedules()
        fixture.add(schedules).assertSuccess()
        val original = fixture.task(schedules)
        fixture.now = Instant.parse(checkNotNull(original.nextRunAt))
        val job = Job()
        try {
            val claimed = checkNotNull(schedules.claim(original.id, original.generation, checkNotNull(original.nextRunAt), job).assertSuccess())
            val blocker = File(fixture.root, "scheduled-tasks.json.new").apply { if (exists()) check(delete()); check(mkdir()) }
            val child = File(blocker, "block").apply { writeText("Occupied temporary output") }
            try {
                assertTrue(schedules.finish(claimed, "completed", "Result").assertFailure().isNotBlank())
                assertEquals(claimed, fixture.task(schedules))
            } finally { check(child.delete()); check(blocker.delete()) }
            schedules.finish(claimed, "completed", "Result").assertSuccess()
            val completed = fixture.task(schedules)
            assertEquals("completed", completed.status)
            assertEquals(claimed.lastRun?.id, completed.lastRun?.id)
            assertEquals("Result", completed.lastRun?.output)
        } finally { job.cancel() }
    }
}
