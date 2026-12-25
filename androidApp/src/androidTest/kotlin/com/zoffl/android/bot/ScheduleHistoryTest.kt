package com.zoffl.android.bot

import com.zoffl.android.bot.fixtures.mockDispatchers
import io.mockk.every
import io.mockk.spyk
import com.zoffl.android.bot.result.assertSuccess

import android.app.Application
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.android.bot.gateway.schedule.ScheduledTask
import com.zoffl.android.bot.gateway.schedule.ScheduledTaskStore
import com.zoffl.android.bot.gateway.schedule.TaskAction
import com.zoffl.android.bot.gateway.schedule.TaskRun
import com.zoffl.android.bot.gateway.schedule.TaskSchedule
import com.zoffl.android.bot.stateful.schedule.ScheduleTasks
import java.io.Closeable
import java.io.File
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import com.zoffl.android.bot.di.deviceModule
import com.zoffl.android.bot.di.sharedModule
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
        private val store = ScheduledTaskStore(app, mockDispatchers(Dispatchers.IO))
        val task = ScheduledTask(UUID.randomUUID().toString(), "Calendar", TaskSchedule.Cron("* * * * *", "UTC"),
            TaskAction.Pi("Check calendar"), "/projects/calendar", generation = UUID.randomUUID().toString(), requestId = "fixture",
            nextRunAt = Instant.now().minusSeconds(1).toString())
        suspend fun save(task: ScheduledTask) { store.save(listOf(task)).assertSuccess() }
        suspend fun load(): ScheduledTask = store.load().assertSuccess().single()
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
        Instant.now().minusSeconds(300L - index * 60).toString(), status = status)

    private suspend fun cancel(schedules: ScheduleTasks, id: String) {
        schedules.cancel(id).assertSuccess()
    }

    @Test
    fun nextClaimRetainsEarlierRunsAndCancellationSurvivesRestart() = runBlocking {
        Fixture().use { fixture ->
            val first = run(1)
            val second = run(2)
            fixture.save(fixture.task.copy(priorRuns = listOf(first), lastRun = second))
            val schedules = fixture.open()
            try {
                val loaded = schedules.tasks().assertSuccess().single()
                assertEquals(listOf(first.id, second.id), (loaded.priorRuns + listOfNotNull(loaded.lastRun)).map { it.id })
                val claimed = requireNotNull(schedules.claim(fixture.task.id, fixture.task.generation, fixture.task.nextRunAt!!).assertSuccess())
                val third = requireNotNull(claimed.lastRun)
                assertEquals(listOf(first, second), claimed.priorRuns)
                assertNull(schedules.claim(fixture.task.id, fixture.task.generation, fixture.task.nextRunAt!!).assertSuccess())
                cancel(schedules, fixture.task.id)
                schedules.finish(claimed, "completed", "Late completion").assertSuccess()
                val reopened = fixture.open()
                val reopenedTask = reopened.tasks().assertSuccess().single()
                val saved = fixture.load()
                val savedRun = requireNotNull(saved.lastRun)
                assertEquals(third.id, savedRun.id)
                assertEquals("cancelled", savedRun.status)
                assertEquals(listOf(first.id, second.id), reopenedTask.priorRuns.map { it.id })
            } finally { cancel(schedules, fixture.task.id) }
        }
    }

    @Test
    fun existingLastRunIsAvailableAndInterruptedRunKeepsItsHistory() = runBlocking {
        Fixture().use { fixture ->
            val previous = run(1)
            fixture.save(fixture.task.copy(lastRun = previous))
            val schedules = fixture.open()
            try {
                assertEquals(previous.id, schedules.tasks().assertSuccess().single().lastRun?.id)
                val claimed = requireNotNull(schedules.claim(fixture.task.id, fixture.task.generation, fixture.task.nextRunAt!!).assertSuccess())
                val reopened = fixture.open()
                val reopenedTask = reopened.tasks().assertSuccess().single()
                val saved = fixture.load()
                val savedRun = requireNotNull(saved.lastRun)
                assertEquals(claimed.lastRun!!.id, savedRun.id)
                assertEquals("interrupted", savedRun.status)
                assertNotNull(savedRun.error)
                assertEquals(listOf(previous.id), reopenedTask.priorRuns.map { it.id })
                assertEquals("completed", reopenedTask.priorRuns.single().status)
                cancel(reopened, fixture.task.id)
            } finally { cancel(schedules, fixture.task.id) }
        }
    }
}
