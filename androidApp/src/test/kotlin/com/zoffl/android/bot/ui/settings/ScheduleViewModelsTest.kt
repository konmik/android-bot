package com.zoffl.android.bot.ui.settings

import androidx.lifecycle.ViewModelStore
import com.zoffl.android.bot.R
import com.zoffl.android.bot.fixtures.mockPermissions
import com.zoffl.android.bot.fixtures.mockProjects
import com.zoffl.android.bot.gateway.device.IntentLaunchSpec
import com.zoffl.android.bot.gateway.permissions.AppPermission
import com.zoffl.android.bot.gateway.permissions.AppPermissionState
import com.zoffl.android.bot.gateway.schedule.AndroidScheduleAlarms
import com.zoffl.android.bot.gateway.schedule.ScheduledTask
import com.zoffl.android.bot.gateway.schedule.TaskAction
import com.zoffl.android.bot.gateway.schedule.TaskRun
import com.zoffl.android.bot.gateway.schedule.TaskSchedule
import com.zoffl.android.bot.stateful.projects.Project
import com.zoffl.android.bot.stateful.projects.ProjectChatsState
import com.zoffl.android.bot.stateful.projects.ProjectsState
import com.zoffl.android.bot.stateful.schedule.ScheduleState
import com.zoffl.android.bot.stateful.schedule.ScheduleTasks
import com.zoffl.android.bot.ui.settings.schedule.ScheduleCadence
import com.zoffl.android.bot.ui.settings.schedule.ScheduleHistoryScreenState
import com.zoffl.android.bot.ui.settings.schedule.ScheduleHistoryViewModel
import com.zoffl.android.bot.ui.settings.schedule.ScheduleScreenState
import com.zoffl.android.bot.ui.settings.schedule.ScheduleTaskStatus
import com.zoffl.android.bot.ui.settings.schedule.ScheduleViewModel
import com.zoffl.android.bot.ui.settings.schedule.parseScheduleCadence
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.UiText
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.time.Instant
import kotlin.test.assertIs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ScheduleViewModelsTest {
    private fun test(action: suspend TestScope.(ViewModelStore) -> Unit) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val models = ViewModelStore()
        try { action(models) } finally { models.clear(); runCurrent(); Dispatchers.resetMain() }
    }

    private fun mockScheduleTasks(
        state: MutableStateFlow<ScheduleState>,
        cancelResult: Result<Unit, String> = Result.Success(Unit),
        deleteResult: Result<Unit, String> = Result.Success(Unit),
        loadResult: Result<List<ScheduledTask>, String> = Result.Success(emptyList()),
    ): ScheduleTasks = mockk {
        every { this@mockk.state } returns state
        coEvery { tasks() } returns loadResult
        coEvery { cancel(any()) } returns cancelResult
        coEvery { delete(any()) } returns deleteResult
    }

    @Test
    fun parsesPlainLanguageCadencesWithoutExposingRawCron() {
        assertEquals(
            ScheduleCadence.OneTime(Instant.parse("2030-05-01T09:30:00Z")),
            parseScheduleCadence(TaskSchedule.At("2030-05-01T09:30:00Z")),
        )
        assertEquals(
            ScheduleCadence.EveryMinutes(15),
            parseScheduleCadence(TaskSchedule.Cron("*/15 * * * *", "America/New_York")),
        )
        assertEquals(
            ScheduleCadence.Hourly(5),
            parseScheduleCadence(TaskSchedule.Cron("5 * * * *", "UTC")),
        )
        assertEquals(
            ScheduleCadence.Daily(8, 30),
            parseScheduleCadence(TaskSchedule.Cron("30 8 * * *", "Europe/Berlin")),
        )
        assertEquals(
            ScheduleCadence.Weekdays(9, 0),
            parseScheduleCadence(TaskSchedule.Cron("0 9 * * 1-5", "UTC")),
        )
        assertEquals(
            ScheduleCadence.Repeating,
            parseScheduleCadence(TaskSchedule.Cron("0 9 1 * *", "UTC")),
        )
    }

    @Test
    fun scheduleViewModelHandlesLoadingUnavailableReadyAndActions() = test { models ->
        val scheduleState = MutableStateFlow<ScheduleState>(ScheduleState.Loading)
        val schedules = mockScheduleTasks(scheduleState)
        val projectState = MutableStateFlow(
            ProjectChatsState(projects = ProjectsState(projects = listOf(Project("Inbox Helper", "inbox")))),
        )
        val permissionState = MutableStateFlow(AppPermissionState(missing = listOf(AppPermission.ExactAlarms)))
        val alarms = mockk<AndroidScheduleAlarms> {
            every { openExactAlarmSettings() } returns Result.Success(Unit)
        }

        val model = ScheduleViewModel(schedules, mockProjects(projectState), mockPermissions(permissionState), alarms)
        models.put("schedule", model)
        assertEquals(ScheduleScreenState.Loading, model.state.value)
        runCurrent()
        coVerify(exactly = 1) { schedules.tasks() }

        scheduleState.value = ScheduleState.Failed("Disk error")
        runCurrent()
        assertEquals(ScheduleScreenState.Unavailable, model.state.value)
        assertEquals(Result.Success(Unit), model.retry())
        coVerify(exactly = 2) { schedules.tasks() }

        val runningTask = ScheduledTask(
            id = "t-running",
            name = "Morning summary",
            schedule = TaskSchedule.Cron("0 8 * * *", "UTC"),
            action = TaskAction.Pi("Summarize unread messages"),
            cwd = "/projects/inbox",
            generation = "g1",
            requestId = "r1",
            status = "running",
            nextRunAt = "2030-05-02T08:00:00Z",
            lastRun = TaskRun("run-1", "2030-05-01T08:00:00Z", "2030-05-01T08:00:01Z", status = "running"),
        )
        val upcomingShell = ScheduledTask(
            id = "t-shell",
            name = null,
            schedule = TaskSchedule.Cron("*/10 * * * *", "UTC"),
            action = TaskAction.Shell("rm -rf /tmp/secret"),
            cwd = "/workspace",
            generation = "g2",
            requestId = "r2",
            status = "scheduled",
            nextRunAt = "2030-05-01T08:10:00Z",
        )
        val pastIntent = ScheduledTask(
            id = "t-past",
            name = null,
            schedule = TaskSchedule.At("2030-04-30T10:00:00Z"),
            action = TaskAction.AndroidIntent(IntentLaunchSpec(action = "android.intent.action.VIEW")),
            cwd = "/projects/unknown",
            generation = "g3",
            requestId = "r3",
            status = "failed",
            nextRunAt = null,
            lastRun = TaskRun("run-2", "2030-04-30T10:00:00Z", "2030-04-30T10:00:01Z", status = "failed", error = "ssh stack trace"),
        )
        scheduleState.value = ScheduleState.Ready(
            mapOf(runningTask.id to runningTask, upcomingShell.id to upcomingShell, pastIntent.id to pastIntent),
        )
        runCurrent()

        val ready = assertIs<ScheduleScreenState.Ready>(model.state.value)
        assertTrue(ready.exactAlarmsMissing)
        assertEquals(1, ready.running.size)
        assertEquals(1, ready.upcoming.size)
        assertEquals(1, ready.history.pastTaskCount)
        assertEquals(2, ready.history.recentRunCount)

        val runningItem = ready.running.single()
        assertEquals(UiText.Literal("Morning summary"), runningItem.title)
        assertEquals("Inbox Helper", runningItem.projectName)
        assertEquals(ScheduleTaskStatus.Running, runningItem.status)
        assertEquals(Instant.parse("2030-05-01T08:00:00Z"), runningItem.lastRun?.dueAt)
        assertFalse(runningItem.lastRun?.failed ?: true)

        val shellItem = ready.upcoming.single()
        assertEquals(UiText.Resource(R.string.schedule_action_command_title), shellItem.title)
        assertEquals(UiText.Resource(R.string.schedule_action_command_description), shellItem.description)
        assertNull(shellItem.projectName)
        assertEquals(ScheduleCadence.EveryMinutes(10), shellItem.cadence)

        permissionState.value = AppPermissionState(missing = emptyList())
        runCurrent()
        assertFalse(assertIs<ScheduleScreenState.Ready>(model.state.value).exactAlarmsMissing)

        assertEquals(Result.Success(Unit), model.openAlarmSettings())
        verify(exactly = 1) { alarms.openExactAlarmSettings() }
        assertEquals(Result.Success(Unit), model.cancel("t-shell"))
        assertEquals(Result.Success(Unit), model.delete("t-shell"))
        coVerify(exactly = 1) { schedules.cancel("t-shell") }
        coVerify(exactly = 1) { schedules.delete("t-shell") }
    }

    @Test
    fun scheduleHistoryViewModelMapsPastTasksAndRecentRuns() = test { models ->
        val scheduleState = MutableStateFlow<ScheduleState>(ScheduleState.Loading)
        val schedules = mockScheduleTasks(scheduleState)
        val projectState = MutableStateFlow(ProjectChatsState())

        val model = ScheduleHistoryViewModel(schedules, mockProjects(projectState))
        models.put("history", model)
        assertEquals(ScheduleHistoryScreenState.Loading, model.state.value)
        runCurrent()
        coVerify(exactly = 1) { schedules.tasks() }

        val activeTask = ScheduledTask(
            id = "t-active",
            name = "Daily brief",
            schedule = TaskSchedule.Cron("0 9 * * *", "UTC"),
            action = TaskAction.Pi("Write brief"),
            cwd = "/workspace",
            generation = "g1",
            requestId = "r1",
            status = "scheduled",
            nextRunAt = "2030-05-02T09:00:00Z",
            lastRun = TaskRun("run-new", "2030-05-01T09:00:00Z", "2030-05-01T09:00:01Z", status = "completed"),
            priorRuns = listOf(
                TaskRun("run-old", "2030-04-30T09:00:00Z", "2030-04-30T09:00:01Z", status = "interrupted", error = "process stopped"),
            ),
        )
        val failedPast = ScheduledTask(
            id = "t-failed",
            name = "Nightly backup",
            schedule = TaskSchedule.At("2030-04-29T22:00:00Z"),
            action = TaskAction.Shell("backup.sh"),
            cwd = "/workspace",
            generation = "g2",
            requestId = "r2",
            status = "failed",
            nextRunAt = null,
            lastRun = TaskRun("run-fail", "2030-04-29T22:00:00Z", "2030-04-29T22:00:01Z", status = "failed", error = "secret error"),
        )
        scheduleState.value = ScheduleState.Ready(mapOf(activeTask.id to activeTask, failedPast.id to failedPast))
        runCurrent()

        val ready = assertIs<ScheduleHistoryScreenState.Ready>(model.state.value)
        assertEquals(listOf("t-failed"), ready.pastTasks.map { it.id })
        assertTrue(ready.pastTasks.single().lastRun?.failed == true)
        assertEquals(listOf("run-new", "run-old", "run-fail"), ready.recentRuns.map { it.id })
        assertEquals(UiText.Resource(R.string.schedule_run_completed_summary), ready.recentRuns[0].summary)
        assertEquals(UiText.Resource(R.string.schedule_run_interrupted_summary), ready.recentRuns[1].summary)
        assertEquals(UiText.Resource(R.string.schedule_run_failed_summary), ready.recentRuns[2].summary)

        assertEquals(Result.Success(Unit), model.delete("t-failed"))
        assertEquals(Result.Success(Unit), model.retry())
        coVerify(exactly = 1) { schedules.delete("t-failed") }
        coVerify(exactly = 2) { schedules.tasks() }
    }
}
