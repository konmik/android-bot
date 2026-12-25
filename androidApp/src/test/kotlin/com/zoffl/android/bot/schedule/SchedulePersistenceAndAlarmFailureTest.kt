package com.zoffl.android.bot.schedule

import android.app.Application
import com.zoffl.android.bot.fixtures.releaseAtomicFileMocks
import com.zoffl.android.bot.fixtures.replaceAtomicFileWrites
import com.zoffl.android.bot.gateway.schedule.ScheduledTask
import com.zoffl.android.bot.gateway.schedule.TaskAction
import com.zoffl.android.bot.gateway.schedule.TaskSchedule
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import java.io.File
import java.time.Instant
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class, sdk = [34])
@OptIn(ExperimentalCoroutinesApi::class)
class SchedulePersistenceAndAlarmFailureTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun mockAtomicFileWrites() = replaceAtomicFileWrites()

        @JvmStatic
        @AfterClass
        fun unmockAtomicFileWrites() = releaseAtomicFileMocks()
    }

    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun unavailableAlarmPermissionDoesNotCreateATaskAndCanBeRetried() = runTest {
        val fixture = ScheduleTestFixture(temporary.newFolder(), StandardTestDispatcher(testScheduler))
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
    fun aRejectedAlarmRollsBackTheTaskAndAllowsTheSameRequestToRetry() = runTest {
        val fixture = ScheduleTestFixture(temporary.newFolder(), StandardTestDispatcher(testScheduler))
        val schedules = fixture.schedules()
        fixture.alarmFailure = "Alarm service unavailable"
        assertEquals("invalid_arguments", fixture.add(schedules).assertFailure().code)
        assertTrue(fixture.list(schedules).isEmpty())
        fixture.alarmFailure = null
        fixture.add(schedules).assertSuccess()
        assertEquals(1, fixture.list(schedules).size)
    }

    @Test
    fun aCancelFailurePublishesRevocationAndADeleteCanBeRetried() = runTest {
        val fixture = ScheduleTestFixture(temporary.newFolder(), StandardTestDispatcher(testScheduler))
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
    fun anUnavailablePersistenceDirectoryDoesNotPublishAnAddedTask() = runTest {
        val fixture = ScheduleTestFixture(temporary.newFolder(), StandardTestDispatcher(testScheduler))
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
    fun nativeAlarmPermissionFailuresAreReportedAndDoNotPreventRetry() = runTest {
        val fixture = ScheduleTestFixture(temporary.newFolder(), StandardTestDispatcher(testScheduler))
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
    fun staleAndMissingDeliveriesCannotClaimAnOccurrence() = runTest {
        val fixture = ScheduleTestFixture(temporary.newFolder(), StandardTestDispatcher(testScheduler))
        val schedules = fixture.schedules()
        fixture.add(schedules).assertSuccess()
        val task = fixture.task(schedules)
        val due = checkNotNull(task.nextRunAt)
        assertNull(schedules.claim("missing", task.generation, due).assertSuccess())
        assertNull(schedules.claim(task.id, "old-generation", due).assertSuccess())
        assertNull(schedules.claim(task.id, task.generation, "2026-01-03T00:00:00Z").assertSuccess())
        fixture.alter(schedules, "cancel", task.id).assertSuccess()
        assertNull(schedules.claim(task.id, task.generation, due).assertSuccess())
        assertEquals("cancelled", fixture.task(schedules).status)
    }

    @Test
    fun typedScheduleFieldsRejectNonStringCronAndTimezoneWithoutAddingTasks() = runTest {
        val fixture = ScheduleTestFixture(temporary.newFolder(), StandardTestDispatcher(testScheduler))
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
    fun aBackupOnlyTaskFileIsRecoveredBeforeListing() = runTest {
        val fixture = ScheduleTestFixture(temporary.newFolder(), StandardTestDispatcher(testScheduler))
        val first = fixture.schedules()
        fixture.add(first).assertSuccess()
        val task = fixture.task(first)
        val file = File(fixture.root, "scheduled-tasks.json")
        val content = file.readText()
        check(file.delete())
        File(file.path + ".bak").writeText(content)
        val recovered = fixture.schedules()
        assertEquals(listOf(task), recovered.tasks().assertSuccess())
        assertTrue(file.isFile)
        assertFalse(File(file.path + ".bak").exists())
    }

    @Test
    fun corruptPersistedTasksAreNotOverwrittenByCommandsOrExecutionBookkeeping() = runTest {
        val fixture = ScheduleTestFixture(temporary.newFolder(), StandardTestDispatcher(testScheduler))
        val file = File(fixture.root, "scheduled-tasks.json").apply { writeText("not-json") }
        val schedules = fixture.schedules()
        assertEquals("invalid_arguments", fixture.add(schedules).assertFailure().code)
        assertEquals("schedule_failed", fixture.command(schedules, "list", buildJsonObject { put("operation", "list") }).assertFailure().code)
        assertTrue(schedules.restore().assertFailure().isNotBlank())
        assertTrue(schedules.deleteForDirectory("/workspace").assertFailure().isNotBlank())
        val task = ScheduledTask("missing", schedule = TaskSchedule.At("2026-01-02T00:00:00Z"),
            action = TaskAction.Pi("Read calendar"), cwd = "/workspace", generation = "generation", requestId = "request")
        assertTrue(schedules.claim(task.id, task.generation, "2026-01-02T00:00:00Z").assertFailure().isNotBlank())
        assertTrue(schedules.finish(task, "completed").assertFailure().isNotBlank())
        assertEquals("not-json", file.readText())
        assertTrue(fixture.armed.isEmpty())
    }

    @Test
    fun anEarlyDeliveryWithAnUnavailableAlarmCanBeRearmedAfterRecovery() = runTest {
        val fixture = ScheduleTestFixture(temporary.newFolder(), StandardTestDispatcher(testScheduler))
        val schedules = fixture.schedules()
        fixture.add(schedules).assertSuccess()
        val task = fixture.task(schedules)
        fixture.alarmFailure = "Alarm service unavailable"
        assertEquals("Alarm service unavailable", schedules.claim(task.id, task.generation,
            checkNotNull(task.nextRunAt)).assertFailure())
        assertTrue(schedules.restore().assertFailure().isNotBlank())
        fixture.alarmFailure = null
        assertNull(schedules.claim(task.id, task.generation, checkNotNull(task.nextRunAt)).assertSuccess())
        schedules.restore().assertSuccess()
        assertEquals("scheduled", fixture.task(schedules).status)
        assertEquals(task.nextRunAt, fixture.armed.getValue(task.id))
    }

    @Test
    fun completionAfterCancellationOrDeletionCannotReviveTheTask() = runTest {
        val fixture = ScheduleTestFixture(temporary.newFolder(), StandardTestDispatcher(testScheduler))
        val schedules = fixture.schedules()
        fixture.add(schedules).assertSuccess()
        val task = fixture.task(schedules)
        fixture.now = Instant.parse("2026-01-02T00:00:00Z")
        val claimed = checkNotNull(schedules.claim(task.id, task.generation, checkNotNull(task.nextRunAt)).assertSuccess())
        fixture.alter(schedules, "cancel", task.id).assertSuccess()
        schedules.finish(claimed, "completed", "late output").assertSuccess()
        assertEquals("cancelled", fixture.task(schedules).status)
        assertEquals("cancelled", fixture.task(schedules).lastRun!!.status)
        fixture.alter(schedules, "delete", task.id).assertSuccess()
        schedules.finish(claimed, "completed", "late output").assertSuccess()
        assertTrue(fixture.list(schedules).isEmpty())
    }

    @Test
    fun alarmFailureDuringClaimLeavesAFinishedOccurrence() = runTest {
        val fixture = ScheduleTestFixture(temporary.newFolder(), StandardTestDispatcher(testScheduler))
        val schedules = fixture.schedules()
        fixture.add(schedules).assertSuccess()
        val task = fixture.task(schedules)
        val due = checkNotNull(task.nextRunAt)
        fixture.now = Instant.parse(due)
        fixture.alarmFailure = "Alarm unavailable"
        assertEquals("Alarm unavailable", schedules.claim(task.id, task.generation, due).assertFailure())
        val saved = fixture.task(schedules)
        assertEquals("failed", saved.status)
        assertEquals("failed", saved.lastRun?.status)
        assertEquals("Alarm unavailable", saved.lastRun?.error)
        assertNull(schedules.claim(task.id, task.generation, due).assertSuccess())
    }

    @Test
    fun lateCompletionLeavesTheCurrentRunCancellableEvenIfAlarmCancellationFails() = runTest {
        val fixture = ScheduleTestFixture(temporary.newFolder(), StandardTestDispatcher(testScheduler))
        val schedules = fixture.schedules()
        fixture.command(schedules, "recurring", buildJsonObject {
            put("operation", "add"); put("cwd", "/workspace"); put("cron", "* * * * *"); put("timezone", "UTC")
            put("action", buildJsonObject { put("type", "pi"); put("prompt", "Read calendar") })
        }).assertSuccess()
        val original = fixture.task(schedules)
        val due = checkNotNull(original.nextRunAt)
        fixture.now = Instant.parse(due)
        val first = checkNotNull(schedules.claim(original.id, original.generation, due).assertSuccess())
        schedules.finish(first, "completed").assertSuccess()
        val nextDue = checkNotNull(first.nextRunAt)
        fixture.now = Instant.parse(nextDue)
        val next = checkNotNull(schedules.claim(first.id, first.generation, nextDue).assertSuccess())
        schedules.finish(first, "completed", "late output").assertSuccess()
        assertEquals(next, fixture.task(schedules))
        schedules.requireActive(next).assertSuccess()

        fixture.alarmFailure = "Alarm unavailable"
        fixture.alter(schedules, "cancel", next.id).assertFailure()
        schedules.requireActive(next).assertFailure()
        assertEquals("cancelled", fixture.task(schedules).lastRun?.status)
    }

    @Test
    fun overlappingCronDeliveryAdvancesTheAlarmWithoutStartingASecondRun() = runTest {
        val fixture = ScheduleTestFixture(temporary.newFolder(), StandardTestDispatcher(testScheduler))
        val schedules = fixture.schedules()
        fixture.command(schedules, "recurring", buildJsonObject {
            put("operation", "add"); put("cwd", "/workspace"); put("cron", "* * * * *"); put("timezone", "UTC")
            put("action", buildJsonObject { put("type", "pi"); put("prompt", "Read calendar") })
        }).assertSuccess()
        val original = fixture.task(schedules)
        fixture.now = Instant.parse(checkNotNull(original.nextRunAt))
        val running = checkNotNull(schedules.claim(original.id, original.generation, checkNotNull(original.nextRunAt)).assertSuccess())
        fixture.now = Instant.parse(checkNotNull(running.nextRunAt))
        fixture.alarmFailure = "Alarm unavailable"
        assertEquals("Alarm unavailable", schedules.claim(running.id, running.generation, checkNotNull(running.nextRunAt)).assertFailure())
        val advanced = fixture.task(schedules)
        assertEquals(running.lastRun, advanced.lastRun)
        assertEquals("2026-01-01T00:03:00Z", advanced.nextRunAt)
        fixture.alarmFailure = null
        schedules.resume().assertSuccess()
        assertEquals(advanced.nextRunAt, fixture.armed.getValue(advanced.id))
        fixture.now = Instant.parse(checkNotNull(advanced.nextRunAt))
        assertNull(schedules.claim(advanced.id, advanced.generation, checkNotNull(advanced.nextRunAt)).assertSuccess())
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
    }

    @Test
    fun failedClaimPersistenceKeepsTheOccurrenceAvailableForRetry() = runTest {
        val fixture = ScheduleTestFixture(temporary.newFolder(), StandardTestDispatcher(testScheduler))
        val schedules = fixture.schedules()
        fixture.add(schedules).assertSuccess()
        val original = fixture.task(schedules)
        fixture.now = Instant.parse(checkNotNull(original.nextRunAt))
        val blocker = File(fixture.root, "scheduled-tasks.json.new").apply { if (exists()) check(delete()); check(mkdir()) }
        val child = File(blocker, "block").apply { writeText("Occupied temporary output") }
        try {
            assertTrue(schedules.claim(original.id, original.generation, checkNotNull(original.nextRunAt)).assertFailure().isNotBlank())
            assertEquals(original, fixture.task(schedules))
            assertEquals(original.nextRunAt, fixture.armed.getValue(original.id))
            check(child.delete()); check(blocker.delete())
            val claimed = checkNotNull(schedules.claim(original.id, original.generation, checkNotNull(original.nextRunAt)).assertSuccess())
            assertEquals("running", claimed.status)
            assertEquals(1, fixture.list(schedules).size)
            schedules.finish(claimed, "completed", "Retried").assertSuccess()
            assertEquals("Retried", fixture.task(schedules).lastRun?.output)
        } finally { child.delete(); blocker.delete() }
    }

    @Test
    fun failedCompletionPersistenceRetainsTheRunningResultForRetry() = runTest {
        val fixture = ScheduleTestFixture(temporary.newFolder(), StandardTestDispatcher(testScheduler))
        val schedules = fixture.schedules()
        fixture.add(schedules).assertSuccess()
        val original = fixture.task(schedules)
        fixture.now = Instant.parse(checkNotNull(original.nextRunAt))
        val claimed = checkNotNull(schedules.claim(original.id, original.generation, checkNotNull(original.nextRunAt)).assertSuccess())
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
    }
}
