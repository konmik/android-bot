package com.zoffl.android.bot.schedule

import android.app.Application
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.android.bot.ScheduleService
import com.zoffl.android.bot.fixtures.mockAppAnalytics
import com.zoffl.android.bot.fixtures.mockCrashReporter
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.device.DeviceSocketGateway
import com.zoffl.android.bot.gateway.device.DeviceSocketRetentionId
import com.zoffl.android.bot.gateway.schedule.AndroidScheduleAlarms
import com.zoffl.android.bot.gateway.schedule.ScheduledTask
import com.zoffl.android.bot.gateway.schedule.ScheduledTaskStore
import com.zoffl.android.bot.gateway.schedule.TaskAction
import com.zoffl.android.bot.gateway.schedule.TaskSchedule
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.device.AndroidAdbSetup
import com.zoffl.android.bot.stateful.device.VirtualScreenSettings
import com.zoffl.android.bot.stateful.projects.ProjectChats
import com.zoffl.android.bot.stateful.schedule.ScheduleTasks
import com.zoffl.android.bot.util.Result
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.spyk
import java.io.Closeable
import java.io.File
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScheduleTimingTest {
    private data class Armed(val id: String, val generation: String, val nextRunAt: String?)

    private class Fixture : Closeable {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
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
        var runTurn: suspend () -> Result<String?, String> = {
            executions++
            Result.Success("result-$executions")
        }
        private val store = ScheduledTaskStore(app, mockDispatchers(Dispatchers.IO))
        private val projects = mockk<ProjectChats> {
            coEvery { runScheduledTurn("/workspace", "Check calendar") } coAnswers { runTurn() }
        }
        val schedules = ScheduleTasks(store, alarms, mockDispatchers())
        val wakeLock = TrackingWakeLock()
        private val socketGateway = mockk<DeviceSocketGateway> {
            coEvery { retain() } returns Result.Success(DeviceSocketRetentionId("timing-socket"))
            coEvery { release(any()) } just Runs
        }

        fun createService(): ScheduleService = ScheduleService(
            schedules,
            mockk<AndroidAdbSetup> { coEvery { start() } returns false },
            mockk<VirtualScreenSettings> { coEvery { ensureLoaded() } returns Result.Success(Unit) },
            socketGateway,
            projects,
            mockk(),
            mockk(),
            mockk(),
            wakeLock.mock,
            mockDispatchers(Dispatchers.IO, Dispatchers.Main.immediate),
            mockAppAnalytics(),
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

        suspend fun runDue(task: Armed) {
            withRunningScheduleService(context, ::createService) {
                val done = wakeLock.prepareRun()
                context.startForegroundService(scheduleDueIntent(context, task.id, task.generation, task.nextRunAt))
                withTimeout(15_000) { done.await() }
            }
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
            fixture.runDue(scheduled)
            repeat(8) { assertNull(fixture.claim(scheduled)) }
            fixture.now = fixture.now.plusSeconds(12)
            assertNull(fixture.claim(scheduled))
            assertEquals(1, fixture.executions)
            assertTrue(fixture.armed.isEmpty())
            val run = fixture.saved().lastRun
            assertNotNull(run)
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
            fixture.runDue(overdue)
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
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            fixture.runTurn = {
                started.complete(Unit)
                release.await()
                fixture.executions++
                Result.Success("result-${fixture.executions}")
            }
            lateinit var following: Armed
            try {
                withRunningScheduleService(fixture.context, fixture::createService) {
                    val firstDone = fixture.wakeLock.prepareRun()
                    fixture.context.startForegroundService(
                        scheduleDueIntent(fixture.context, scheduled.id, scheduled.generation, scheduled.nextRunAt),
                    )
                    withTimeout(15_000) { started.await() }
                    val next = fixture.armed.getValue(scheduled.id)
                    fixture.now = Instant.parse(next.nextRunAt)
                    assertNull(fixture.claim(next))
                    following = fixture.armed.getValue(scheduled.id)
                    assertEquals(fixture.now.plusSeconds(60).toString(), following.nextRunAt)
                    release.complete(Unit)
                    withTimeout(15_000) { firstDone.await() }
                }
            } finally {
                release.complete(Unit)
            }
            assertEquals(1, fixture.executions)
            fixture.runTurn = {
                fixture.executions++
                Result.Success("result-${fixture.executions}")
            }
            fixture.now = Instant.parse(following.nextRunAt)
            fixture.runDue(following)
            assertEquals(2, fixture.executions)
        }
    }
}
