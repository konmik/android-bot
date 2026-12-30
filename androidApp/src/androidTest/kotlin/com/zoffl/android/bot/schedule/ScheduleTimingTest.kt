package com.zoffl.android.bot.schedule

import com.zoffl.android.bot.fixtures.mockCrashReporter
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.schedule.AndroidScheduleAlarms
import com.zoffl.android.bot.gateway.schedule.ScheduledTask
import com.zoffl.android.bot.gateway.schedule.ScheduledTaskStore
import com.zoffl.android.bot.gateway.schedule.TaskAction
import com.zoffl.android.bot.gateway.schedule.TaskSchedule
import com.zoffl.android.bot.stateful.device.DeviceSocketServer
import com.zoffl.android.bot.ScheduleService
import com.zoffl.android.bot.stateful.device.AndroidAdbSetup
import com.zoffl.android.bot.stateful.device.VirtualScreenSettings
import com.zoffl.android.bot.stateful.projects.ProjectChats
import com.zoffl.android.bot.stateful.schedule.ScheduleTasks
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.Dispatchers

import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.result.assertSuccess
import android.app.Application
import androidx.test.platform.app.InstrumentationRegistry
import java.io.Closeable
import java.io.File
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScheduleTimingTest {
    private data class Armed(val id: String, val generation: String, val nextRunAt: String?)

    private class Fixture : Closeable {
        private val context = InstrumentationRegistry.getInstrumentation().targetContext
        private val root = File(context.cacheDir, "schedule-timing-${UUID.randomUUID()}").apply { mkdirs() }
        private val app = spyk(context.applicationContext as Application).apply {
            every { filesDir } answers { root }
        }
        var now: Instant = Instant.parse("2026-01-01T00:00:00Z")
        val armed = linkedMapOf<String, Armed>()
        private val alarms = mockk<AndroidScheduleAlarms> {
            every { currentTime() } answers { now }
            coEvery { canSchedule() } returns Result.Success(true)
            coEvery { arm(any(), any(), any(), any()) } answers {
                val item = Armed(firstArg(), secondArg(), thirdArg())
                armed[item.id] = item
                Result.Success(Unit)
            }
            coEvery { cancel(any(), any(), any()) } answers {
                armed.remove(firstArg())
                Result.Success(Unit)
            }
        }
        var executions = 0
        private val store = ScheduledTaskStore(app, mockDispatchers(Dispatchers.IO))
        private val projects = mockk<ProjectChats> {
            coEvery { runScheduledTurn("/workspace", "Check calendar") } coAnswers {
                executions++
                Result.Success("result-$executions")
            }
        }
        val schedules = ScheduleTasks(store, alarms, mockDispatchers())
        private val runner = ScheduleService(
            schedules,
            mockk<AndroidAdbSetup> { coEvery { start() } returns false },
            mockk<VirtualScreenSettings> { coEvery { ensureLoaded() } returns Result.Success(Unit) },
            mockk<DeviceSocketServer> { coEvery { start() } returns Result.Success(Unit) },
            projects,
            mockk(),
            mockk(),
            mockk(),
            mockk(),
            mockDispatchers(Dispatchers.IO, Dispatchers.Main.immediate),
            mockk(relaxed = true),
            mockCrashReporter(),
        )

        suspend fun add(cron: Boolean = false): Armed {
            val next = if (cron) now.plusSeconds(60) else now.plusSeconds(5)
            val schedule = if (cron) TaskSchedule.Cron("* * * * *", "UTC") else TaskSchedule.At(next.toString())
            val task = schedules.add(
                requestId = UUID.randomUUID().toString(),
                name = null,
                schedule = schedule,
                action = TaskAction.Pi("Check calendar"),
                cwd = "/workspace",
                timeoutSeconds = 300,
                nextRunAt = next,
            ).assertSuccess()
            return armed.getValue(task.id)
        }

        suspend fun saved(): ScheduledTask = store.load().assertSuccess().single()

        suspend fun claim(task: Armed) = schedules.claim(task.id, task.generation, requireNotNull(task.nextRunAt)).assertSuccess()

        suspend fun complete(task: ScheduledTask) {
            val result = runner.execute(task).assertSuccess()
            schedules.finish(task, result.first, result.second).assertSuccess()
        }

        override fun close() { root.deleteRecursively() }
    }

    @Test
    fun earlyDeliveryRearmsUntilTheExactDeadlineAndCompletedDeliveryCannotReplay() = runBlocking {
        Fixture().use { fixture ->
            val scheduled = fixture.add()
            assertNull(fixture.claim(scheduled))
            assertEquals(scheduled.nextRunAt, fixture.armed.getValue(scheduled.id).nextRunAt)
            fixture.now = fixture.now.plusSeconds(5).minusNanos(1)
            assertNull(fixture.claim(scheduled))
            fixture.now = fixture.now.plusNanos(1)
            val running = requireNotNull(fixture.claim(scheduled))
            fixture.complete(running)
            repeat(8) { assertNull(fixture.claim(scheduled)) }
            fixture.now = fixture.now.plusSeconds(12)
            assertNull(fixture.claim(scheduled))
            assertEquals(1, fixture.executions)
            assertTrue(fixture.armed.isEmpty())
            val run = fixture.saved().lastRun
            assertEquals(running.lastRun?.id, run?.id)
            assertEquals("completed", run?.status)
            assertEquals("result-1", run?.output)
        }
    }

    @Test
    fun restoringAnOverdueTaskRepeatedlyRunsItOnlyOnce() = runBlocking {
        Fixture().use { fixture ->
            val scheduled = fixture.add()
            fixture.armed.clear()
            fixture.now = fixture.now.plusSeconds(6)
            assertEquals(0, fixture.executions)
            repeat(2) { fixture.schedules.restore().assertSuccess() }
            val overdue = fixture.armed.getValue(scheduled.id)
            assertEquals(scheduled.nextRunAt, overdue.nextRunAt)
            val running = requireNotNull(fixture.claim(overdue))
            fixture.complete(running)
            fixture.schedules.restore().assertSuccess()
            fixture.now = fixture.now.plusSeconds(60)
            assertNull(fixture.claim(overdue))
            assertEquals(1, fixture.executions)
            assertTrue(fixture.armed.isEmpty())
        }
    }

    @Test
    fun recurringDeliverySkipsAnActiveRunAndPreservesItsNextOccurrence() = runBlocking {
        Fixture().use { fixture ->
            val scheduled = fixture.add(cron = true)
            fixture.now = Instant.parse(scheduled.nextRunAt)
            val running = requireNotNull(fixture.claim(scheduled))
            val next = fixture.armed.getValue(scheduled.id)
            fixture.now = Instant.parse(next.nextRunAt)
            assertNull(fixture.claim(next))
            val following = fixture.armed.getValue(scheduled.id)
            assertEquals(fixture.now.plusSeconds(60).toString(), following.nextRunAt)
            fixture.complete(running)
            assertEquals(1, fixture.executions)
            fixture.now = Instant.parse(following.nextRunAt)
            val nextRun = fixture.claim(following)
            assertNotNull(nextRun)
            fixture.complete(requireNotNull(nextRun))
            assertEquals(2, fixture.executions)
        }
    }
}
