package com.zoffl.mybot.schedule

import kotlinx.coroutines.Dispatchers
import com.zoffl.mybot.fixtures.mockDispatchers
import android.app.Application
import com.zoffl.mybot.gateway.schedule.AndroidScheduleAlarms
import com.zoffl.mybot.gateway.schedule.ScheduledTask
import com.zoffl.mybot.gateway.schedule.ScheduledTaskStore
import com.zoffl.mybot.gateway.schedule.TaskAction
import com.zoffl.mybot.gateway.schedule.TaskSchedule
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.service.schedule.ScheduleService
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.projects.ProjectLock
import com.zoffl.mybot.stateful.projects.ProjectSession
import com.zoffl.mybot.stateful.schedule.ScheduleTasks
import com.zoffl.mybot.testDeviceControl
import com.zoffl.mybot.util.Result
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import java.time.Instant
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ScheduleResumeTest {
    @get:Rule val temporary = TemporaryFolder()

    private inner class Fixture(private val dispatcher: CoroutineDispatcher) {
        private val deviceControl = testDeviceControl(dispatcher)
        private val root = temporary.newFolder()
        private val app = spyk(RuntimeEnvironment.getApplication()) {
            every { filesDir } returns root
        }
        var now: Instant = Instant.parse("2026-01-01T00:00:00Z")
        val armed = linkedMapOf<String, String?>()
        private val alarms = mockk<AndroidScheduleAlarms> {
            every { currentTime() } answers { now }
            coEvery { canSchedule() } answers { Result.Success(true) }
            coEvery { arm(any(), any(), any(), any()) } answers {
                armed[firstArg()] = thirdArg()
                Result.Success(Unit)
            }
            coEvery { cancel(any(), any(), any()) } answers {
                armed.remove(firstArg())
                Result.Success(Unit)
            }
        }
        val task = ScheduledTask(
            "task", schedule = TaskSchedule.Cron("* * * * *", "UTC"),
            action = TaskAction.Pi("Check calendar"), cwd = "/workspace",
            generation = "generation", requestId = "request", nextRunAt = "2026-01-01T00:01:00Z",
        )
        var executions = 0
        private val session = mockk<ProjectSession> {
            coEvery { runScheduledTurn("Check calendar") } coAnswers {
                executions++
                Result.Success("checked")
            }
        }
        private val projects = mockk<ProjectChats> {
            coEvery { sessionForScheduled(task.cwd) } returns Result.Success(session)
        }

        suspend fun seed(): Fixture {
            ScheduledTaskStore(app, mockDispatchers(dispatcher)).save(listOf(task)).assertSuccess()
            return this
        }

        fun schedules(): ScheduleTasks = ScheduleTasks(ScheduledTaskStore(app, mockDispatchers(dispatcher)), alarms, mockDispatchers())

        fun service(schedules: ScheduleTasks): ScheduleService = ScheduleService(
            schedules, mockk(), projects, mockk(), deviceControl, ProjectLock(mockDispatchers()), mockk(), mockDispatchers(dispatcher, Dispatchers.Main.immediate),
        )
    }

    @Test
    fun repeatedActivityResumeKeepsAnAlreadyDueOccurrenceAndExecutesItOnce() = runTest {
        val fixture = Fixture(StandardTestDispatcher(testScheduler)).seed()
        val schedules = fixture.schedules()
        schedules.resume().assertSuccess()
        fixture.now = Instant.parse("2026-01-01T00:01:01Z")

        repeat(2) { schedules.resume().assertSuccess() }

        assertEquals(fixture.task.nextRunAt, fixture.armed.getValue(fixture.task.id))
        val claimed = requireNotNull(schedules.claim(fixture.task.id, fixture.task.generation, fixture.task.nextRunAt!!).assertSuccess())
        val result = fixture.service(schedules).execute(claimed).assertSuccess()
        schedules.finish(claimed, result.first, result.second).assertSuccess()
        assertEquals(1, fixture.executions)
        assertEquals("2026-01-01T00:02:00Z", fixture.armed.getValue(fixture.task.id))
        assertNull(schedules.claim(fixture.task.id, fixture.task.generation, fixture.task.nextRunAt).assertSuccess())
    }

    @Test
    fun recoveryRestoreSkipsMissedRecurringOccurrences() = runTest {
        val fixture = Fixture(StandardTestDispatcher(testScheduler)).seed()
        val schedules = fixture.schedules()
        schedules.restore().assertSuccess()
        fixture.now = Instant.parse("2026-01-01T00:01:01Z")

        schedules.restore().assertSuccess()

        assertEquals("2026-01-01T00:02:00Z", fixture.armed.getValue(fixture.task.id))
        assertEquals(0, fixture.executions)
    }

    @Test
    fun firstActivityResumeAfterReloadSkipsMissedRecurringOccurrences() = runTest {
        val fixture = Fixture(StandardTestDispatcher(testScheduler)).seed()
        fixture.schedules().resume().assertSuccess()
        fixture.now = Instant.parse("2026-01-01T00:01:01Z")

        fixture.schedules().resume().assertSuccess()

        assertEquals("2026-01-01T00:02:00Z", fixture.armed.getValue(fixture.task.id))
        assertEquals(0, fixture.executions)
    }
}
