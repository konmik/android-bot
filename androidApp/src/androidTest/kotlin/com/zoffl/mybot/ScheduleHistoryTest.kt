package com.zoffl.mybot

import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import com.zoffl.mybot.result.assertSuccess

import android.app.Application
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.stateful.schedule.ScheduleTasks
import com.zoffl.mybot.stateful.schedule.TaskReference
import com.zoffl.mybot.stateful.schedule.ScheduledTask
import com.zoffl.mybot.stateful.schedule.TaskAction
import com.zoffl.mybot.stateful.schedule.TaskRun
import com.zoffl.mybot.stateful.schedule.TaskSchedule
import java.io.Closeable
import java.io.File
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.Job
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import com.zoffl.mybot.di.deviceModule
import com.zoffl.mybot.di.sharedModule
import org.koin.android.ext.koin.androidContext
import org.koin.core.KoinApplication
import org.koin.dsl.koinApplication

class ScheduleHistoryTest {
    @get:Rule val exactAlarms = ExactAlarmAccessRule()

    private class Fixture : Closeable {
        private val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(context.cacheDir, "schedule-history-${UUID.randomUUID()}").apply { mkdirs() }
        private val app = spyk(context.applicationContext as Application).apply {
            every { filesDir } answers { root }
        }
        private val containers = mutableListOf<KoinApplication>()
        val task = ScheduledTask(UUID.randomUUID().toString(), "Calendar", TaskSchedule.Cron("* * * * *", "UTC"),
            TaskAction.Pi("Check calendar"), "/projects/calendar", generation = UUID.randomUUID().toString(), requestId = "fixture",
            nextRunAt = Instant.now().minusSeconds(1).toString())
        fun save(task: ScheduledTask) { File(root, "scheduled-tasks.json").writeText(Json.encodeToString(listOf(task))) }
        fun open(): ScheduleTasks = koinApplication {
            androidContext(app)
            modules(sharedModule(), deviceModule())
        }.also(containers::add).koin.get()
        override fun close() {
            containers.forEach(KoinApplication::close)
            root.deleteRecursively()
        }
    }

    private fun run(index: Int, status: String = "completed") = TaskRun(UUID.randomUUID().toString(), "2026-10-26T10:00:00Z",
        Instant.now().minusSeconds(300L - index * 60).toString(), status = status, sessionId = UUID.randomUUID().toString())

    private fun cancel(schedules: ScheduleTasks, id: String) {
        schedules.command(UUID.randomUUID().toString(), buildJsonObject { put("operation", "cancel"); put("id", TaskReference.encode(id)) }).assertSuccess()
    }

    @Test
    fun nextClaimRetainsEarlierRunsAndCancellationSurvivesRestart() {
        Fixture().use { fixture ->
            val first = run(1)
            val second = run(2)
            fixture.save(fixture.task.copy(priorRuns = listOf(first), lastRun = second))
            val schedules = fixture.open()
            val job = Job()
            try {
                assertEquals(listOf(second.id, first.id), schedules.state.value.runs.getValue(fixture.task.cwd).map { it.id })
                val claimed = requireNotNull(schedules.claim(fixture.task.id, fixture.task.generation, fixture.task.nextRunAt!!, job).assertSuccess())
                val third = requireNotNull(claimed.lastRun)
                assertNull(third.sessionId)
                assertEquals(listOf(first, second), claimed.priorRuns)
                assertNull(schedules.claim(fixture.task.id, fixture.task.generation, fixture.task.nextRunAt!!, Job()).assertSuccess())
                cancel(schedules, fixture.task.id)
                schedules.finish(claimed, "completed", "Late completion").assertSuccess()
                assertTrue(job.isCancelled)
                val reopened = fixture.open()
                val runs = reopened.state.value.runs.getValue(fixture.task.cwd)
                val saved = Json.decodeFromString<List<ScheduledTask>>(File(fixture.root, "scheduled-tasks.json").readText()).single()
                val savedRun = requireNotNull(saved.lastRun)
                assertEquals(third.id, savedRun.id)
                assertEquals("cancelled", savedRun.status)
                assertEquals(listOf(second.id, first.id), runs.map { it.id })
                assertEquals(listOf(second.sessionId, first.sessionId), runs.map { it.sessionId })
                assertFalse(reopened.state.value.runs.containsKey("/projects/calendar/child"))
            } finally { cancel(schedules, fixture.task.id); job.cancel() }
        }
    }

    @Test
    fun existingLastRunIsAvailableAndInterruptedRunKeepsItsHistory() {
        Fixture().use { fixture ->
            val previous = run(1)
            fixture.save(fixture.task.copy(lastRun = previous))
            val schedules = fixture.open()
            val job = Job()
            try {
                assertEquals(previous.sessionId, schedules.state.value.runs.getValue(fixture.task.cwd).single().sessionId)
                val claimed = requireNotNull(schedules.claim(fixture.task.id, fixture.task.generation, fixture.task.nextRunAt!!, job).assertSuccess())
                val reopened = fixture.open()
                val runs = reopened.state.value.runs.getValue(fixture.task.cwd)
                val saved = Json.decodeFromString<List<ScheduledTask>>(File(fixture.root, "scheduled-tasks.json").readText()).single()
                val savedRun = requireNotNull(saved.lastRun)
                assertEquals(claimed.lastRun!!.id, savedRun.id)
                assertEquals("interrupted", savedRun.status)
                assertNotNull(savedRun.error)
                assertNull(claimed.lastRun!!.sessionId)
                assertEquals(listOf(previous.id), runs.map { it.id })
                assertEquals("completed", runs.single().status)
                cancel(reopened, fixture.task.id)
            } finally { cancel(schedules, fixture.task.id); job.cancel() }
        }
    }
}
