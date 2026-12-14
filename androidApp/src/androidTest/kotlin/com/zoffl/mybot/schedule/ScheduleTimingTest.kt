package com.zoffl.mybot.schedule

import com.zoffl.mybot.fixtures.mockScheduledConversations
import com.zoffl.mybot.fixtures.mockScheduledProjects
import com.zoffl.mybot.service.schedule.ScheduledPromptRunner
import com.zoffl.mybot.stateful.chat.ConversationOrigin
import com.zoffl.mybot.stateful.projects.ProjectLock
import com.zoffl.mybot.stateful.projects.ProjectSession
import com.zoffl.mybot.stateful.projects.SessionLocation
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.Dispatchers

import com.zoffl.mybot.testDeviceControl
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.result.assertSuccess
import android.app.Application
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.runtime.linuxProcesses
import java.io.Closeable
import java.io.File
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.zoffl.mybot.gateway.schedule.AndroidScheduleAlarms
import com.zoffl.mybot.stateful.schedule.ScheduleTasks
import com.zoffl.mybot.stateful.schedule.TaskReference
import com.zoffl.mybot.util.appJson
import com.zoffl.mybot.stateful.schedule.ScheduledTask
import com.zoffl.mybot.stateful.schedule.TaskAction

class ScheduleTimingTest {
    private class Fixture : Closeable {
        private val context = InstrumentationRegistry.getInstrumentation().targetContext
        private val root = File(context.cacheDir, "schedule-timing-${UUID.randomUUID()}").apply { mkdirs() }
        private val app = spyk(context.applicationContext as Application).apply {
            every { filesDir } answers { root }
        }
        var now: Instant = Instant.parse("2026-01-01T00:00:00Z")
        val armed = linkedMapOf<String, ScheduledTask>()
        private val alarms = mockk<AndroidScheduleAlarms> {
            every { currentTime() } answers { now }
            every { canSchedule() } returns true
            every { arm(any(), any()) } answers { val task = firstArg<ScheduledTask>(); armed[task.id] = task; Result.Success(Unit) }
            every { cancel(any()) } answers { armed.remove(firstArg<ScheduledTask>().id); Result.Success(Unit) }
        }
        var executions = 0
        private val location = SessionLocation("session", "/workspace", ConversationOrigin.OpenChat)
        private val session = mockk<ProjectSession>()
        private val conversations = mockScheduledConversations(location, session)
        val schedules = ScheduleTasks(app, linuxProcesses(app), alarms, testDeviceControl(), Dispatchers.IO,
            conversations, ProjectLock())
        private val runner = spyk(ScheduledPromptRunner(schedules, mockScheduledProjects(location), conversations)) {
            coEvery { run(session, any(), "Check calendar") } coAnswers {
                executions++
                Result.Success("result-$executions")
            }
        }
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
            return armed.getValue(requireNotNull(TaskReference.decode(response.getValue("task").jsonObject.getValue("id").jsonPrimitive.content)))
        }

        fun saved(): ScheduledTask = appJson.decodeFromString<List<ScheduledTask>>(File(root, "scheduled-tasks.json").readText()).single()

        fun claim(task: ScheduledTask) = schedules.claim(task.id, task.generation, requireNotNull(task.nextRunAt), job).assertSuccess()

        suspend fun complete(task: ScheduledTask) {
            val result = runner.execute(task, task.action as TaskAction.Pi).assertSuccess()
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
