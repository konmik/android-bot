package com.zoffl.mybot.schedule

import com.zoffl.mybot.stateful.schedule.PromptDispatch
import com.zoffl.mybot.stateful.schedule.ScheduledPromptRunner
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.Dispatchers

import com.zoffl.mybot.testDeviceControl
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.assertSuccess
import android.app.Application
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.runtime.agentProcessLauncher
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.serialization.json.Json
import com.zoffl.mybot.gateway.schedule.ScheduleAlarms
import com.zoffl.mybot.stateful.schedule.ScheduleTasks
import com.zoffl.mybot.stateful.schedule.ScheduledTask

class ScheduleTimingTest {
    private class Fixture : AutoCloseable {
        private val context = InstrumentationRegistry.getInstrumentation().targetContext
        private val root = File(context.cacheDir, "schedule-timing-${UUID.randomUUID()}").apply { mkdirs() }
        private val app = spyk(context.applicationContext as Application).apply {
            every { filesDir } answers { root }
        }
        var now: Instant = Instant.parse("2026-01-01T00:00:00Z")
        private val clock = mockk<Clock> {
            every { instant() } answers { now }
            every { zone } returns ZoneOffset.UTC
            every { withZone(any()) } answers { Clock.fixed(now, firstArg()) }
        }
        val armed = linkedMapOf<String, ScheduledTask>()
        private val alarms = mockk<ScheduleAlarms> {
            every { canSchedule() } returns true
            every { arm(any(), any()) } answers { val task = firstArg<ScheduledTask>(); armed[task.id] = task; Result.Success(Unit) }
            every { cancel(any()) } answers { armed.remove(firstArg<ScheduledTask>().id); Result.Success(Unit) }
        }
        var executions = 0
        val schedules = ScheduleTasks(app, agentProcessLauncher(app), clock, alarms, deviceControl = testDeviceControl(), ioDispatcher = Dispatchers.IO, runPi = mockk<ScheduledPromptRunner> {
                coEvery { this@mockk.invoke(any(), any(), any()) } coAnswers {
                    val dispatch = thirdArg<PromptDispatch>()
            dispatch("session", mockk<() -> Boolean> { every { this@mockk.invoke() } answers { executions++; true } }).assertSuccess()
            Result.Success("result-$executions")

                }
            })
        val job = Job()

        fun add(cron: Boolean = false): ScheduledTask {
            val response = schedules.command(UUID.randomUUID().toString(), buildJsonObject {
                put("operation", "add")
                put("cwd", "/workspace")
                if (cron) {
                    put("cron", "* * * * *")
                    put("timezone", "UTC")
                } else put("at", now.plusSeconds(5).toString())
                put("action", buildJsonObject { put("type", "pi"); put("prompt", "Check calendar") })
            }).assertSuccess()
            return armed.getValue(response.getValue("task").jsonObject.getValue("id").jsonPrimitive.content)
        }

        fun claim(task: ScheduledTask) = schedules.claim(task.id, task.generation, requireNotNull(task.nextRunAt), job).assertSuccess()

        suspend fun complete(task: ScheduledTask) {
            val result = schedules.execute(task).assertSuccess()
            schedules.finish(task, result.first, result.second).assertSuccess()
        }

        override fun close() { job.cancel(); root.deleteRecursively() }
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
            val saved = fixture.schedules.command("list", buildJsonObject { put("operation", "list") }).assertSuccess()
            val run = saved.getValue("tasks").let { Json.decodeFromJsonElement<List<ScheduledTask>>(it) }.single().lastRun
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
