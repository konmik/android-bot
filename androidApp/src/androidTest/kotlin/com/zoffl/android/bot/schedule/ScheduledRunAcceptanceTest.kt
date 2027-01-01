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
import com.zoffl.android.bot.result.assertFailure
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test

class ScheduledRunAcceptanceTest {
    private class Fixture : Closeable {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        private val root = File(context.cacheDir, "scheduled-run-${UUID.randomUUID()}").apply { mkdirs() }
        val app = spyk(context.applicationContext as Application).apply {
            every { filesDir } answers { root }
        }
        private val due = Instant.now().minusSeconds(1).toString()
        val task = ScheduledTask(
            UUID.randomUUID().toString(), "Calendar", TaskSchedule.At(due), TaskAction.Pi("Check calendar"),
            "/projects/calendar", generation = UUID.randomUUID().toString(), requestId = "fixture", nextRunAt = due,
        )
        private val store = ScheduledTaskStore(app, mockDispatchers(Dispatchers.IO))

        suspend fun save() = store.save(listOf(task)).assertSuccess()
        fun corrupt() = File(root, "scheduled-tasks.json").writeText("invalid-json")
        fun contents() = File(root, "scheduled-tasks.json").readText()
        suspend fun saved(): ScheduledTask = store.load().assertSuccess().single()
        fun schedules() = ScheduleTasks(store, AndroidScheduleAlarms(app, mockDispatchers(Dispatchers.IO)), mockDispatchers())

        override fun close() { root.deleteRecursively() }
    }

    @Test
    fun corruptSavedTasksRemainFailuresWithoutOverwritingTheFile() = runBlocking {
        Fixture().use { fixture ->
            fixture.corrupt()
            val schedules = fixture.schedules()
            schedules.restore().assertFailure()
            schedules.tasks().assertFailure()
            assertEquals("invalid-json", fixture.contents())
        }
    }

    @Test
    fun completedRunKeepsItsSessionAndOutputAfterReload() = runBlocking {
        Fixture().use { fixture ->
            fixture.save()
            var sends = 0
            val prompt = (fixture.task.action as TaskAction.Pi).prompt
            val projects = mockk<ProjectChats> {
                coEvery { runScheduledTurn(fixture.task.cwd, prompt) } coAnswers {
                    val run = requireNotNull(fixture.saved().lastRun)
                    assertEquals("running", run.status)
                    sends++
                    Result.Success("Calendar checked")
                }
            }
            val schedules = fixture.schedules()
            val wakeLock = TrackingWakeLock()
            val socketGateway = mockk<DeviceSocketGateway> {
                coEvery { retain() } returns Result.Success(DeviceSocketRetentionId("acceptance-socket"))
                coEvery { release(any()) } just Runs
            }
            withRunningScheduleService(fixture.context, {
                ScheduleService(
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
            }) {
                val done = wakeLock.prepareRun()
                fixture.context.startForegroundService(scheduleDueIntent(fixture.context, fixture.task))
                withTimeout(15_000) { done.await() }
            }
            val reopened = fixture.schedules()
            val run = requireNotNull(reopened.tasks().assertSuccess().single().lastRun)
            assertEquals(1, sends)
            assertEquals("completed", fixture.saved().status)
            assertEquals("completed", run.status)
            assertEquals("Calendar checked", run.output)
            assertEquals("Calendar checked", fixture.saved().lastRun!!.output)
        }
    }
}
