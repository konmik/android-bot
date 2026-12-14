package com.zoffl.mybot.schedule



import com.zoffl.mybot.fixtures.mockScheduledConversations
import com.zoffl.mybot.fixtures.mockScheduledProjects
import com.zoffl.mybot.service.schedule.ScheduledPromptRunner
import com.zoffl.mybot.stateful.chat.ConversationOrigin
import com.zoffl.mybot.stateful.projects.ProjectLock
import com.zoffl.mybot.stateful.projects.ProjectSession
import com.zoffl.mybot.stateful.projects.SessionLocation
import io.mockk.*
import com.zoffl.mybot.testDeviceControl
import android.app.Application
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.gateway.runtime.LinuxProcesses
import com.zoffl.mybot.util.appJson
import java.io.File
import java.time.Instant
import kotlinx.coroutines.Job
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
import com.zoffl.mybot.gateway.schedule.AndroidScheduleAlarms
import com.zoffl.mybot.stateful.schedule.ScheduleTasks
import com.zoffl.mybot.stateful.schedule.ScheduledTask
import com.zoffl.mybot.stateful.schedule.TaskAction
import com.zoffl.mybot.stateful.schedule.TaskSchedule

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
        val armed = linkedMapOf<String, ScheduledTask>()
        private val alarms = mockk<AndroidScheduleAlarms> {
            every { currentTime() } answers { now }
            every { canSchedule() } answers { true }
            every { arm(any(), any()) } answers {
                val task = firstArg<ScheduledTask>()
                armed[task.id] = task
                Result.Success(Unit)
            }
            every { cancel(any()) } answers {
                val task = firstArg<ScheduledTask>()
                armed.remove(task.id)
                Result.Success(Unit)
            }
        }
        val task = ScheduledTask(
            "task", schedule = TaskSchedule.Cron("* * * * *", "UTC"),
            action = TaskAction.Pi("Check calendar"), cwd = "/workspace",
            generation = "generation", requestId = "request", nextRunAt = "2026-01-01T00:01:00Z",
        )
        var executions = 0

        init { File(root, "scheduled-tasks.json").writeText(appJson.encodeToString(listOf(task))) }

        private val location = SessionLocation("session", task.cwd, ConversationOrigin.OpenChat)
        private val session = mockk<ProjectSession>()

        fun schedules(): ScheduleTasks {
            val launcher = mockk<LinuxProcesses>()
            return ScheduleTasks(app, launcher, alarms, deviceControl, dispatcher,
                mockScheduledConversations(location, session), ProjectLock())
        }

        fun runner(schedules: ScheduleTasks): ScheduledPromptRunner = spyk(
            ScheduledPromptRunner(schedules, mockScheduledProjects(location), mockScheduledConversations(location, session)),
        ) {
            coEvery { run(session, any(), "Check calendar") } coAnswers {
                executions++
                Result.Success("checked")
            }
        }
    }

    @Test
    fun repeatedActivityResumeKeepsAnAlreadyDueOccurrenceAndExecutesItOnce() = runTest {
        val fixture = Fixture(StandardTestDispatcher(testScheduler))
        val schedules = fixture.schedules()
        schedules.resume().assertSuccess()
        fixture.now = Instant.parse("2026-01-01T00:01:01Z")

        repeat(2) { schedules.resume().assertSuccess() }

        assertEquals(fixture.task.nextRunAt, fixture.armed.getValue(fixture.task.id).nextRunAt)
        val job = Job()
        try {
            val claimed = requireNotNull(schedules.claim(fixture.task.id, fixture.task.generation, fixture.task.nextRunAt!!, job).assertSuccess())
            val result = fixture.runner(schedules).execute(claimed, claimed.action as TaskAction.Pi).assertSuccess()
            schedules.finish(claimed, result.first, result.second).assertSuccess()
            assertEquals(1, fixture.executions)
            assertEquals("2026-01-01T00:02:00Z", fixture.armed.getValue(fixture.task.id).nextRunAt)
            assertNull(schedules.claim(fixture.task.id, fixture.task.generation, fixture.task.nextRunAt, job).assertSuccess())
        } finally { job.cancel() }
    }

    @Test
    fun recoveryRestoreSkipsMissedRecurringOccurrences() = runTest {
        val fixture = Fixture(StandardTestDispatcher(testScheduler))
        val schedules = fixture.schedules()
        schedules.restore().assertSuccess()
        fixture.now = Instant.parse("2026-01-01T00:01:01Z")

        schedules.restore().assertSuccess()

        assertEquals("2026-01-01T00:02:00Z", fixture.armed.getValue(fixture.task.id).nextRunAt)
        assertEquals(0, fixture.executions)
    }

    @Test
    fun firstActivityResumeAfterReloadSkipsMissedRecurringOccurrences() = runTest {
        val fixture = Fixture(StandardTestDispatcher(testScheduler))
        fixture.schedules().resume().assertSuccess()
        fixture.now = Instant.parse("2026-01-01T00:01:01Z")

        fixture.schedules().resume().assertSuccess()

        assertEquals("2026-01-01T00:02:00Z", fixture.armed.getValue(fixture.task.id).nextRunAt)
        assertEquals(0, fixture.executions)
    }
}
