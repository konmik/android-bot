package com.zoffl.android.bot.schedule

import kotlinx.coroutines.Dispatchers
import com.zoffl.android.bot.fixtures.mockAppAnalytics
import com.zoffl.android.bot.fixtures.mockCrashReporter
import com.zoffl.android.bot.fixtures.mockDispatchers
import android.app.Application
import android.app.NotificationManager
import android.content.Intent
import com.zoffl.android.bot.R
import com.zoffl.android.bot.gateway.device.DeviceSocketGateway
import com.zoffl.android.bot.gateway.device.DeviceSocketRetentionId
import com.zoffl.android.bot.gateway.schedule.AndroidScheduleAlarms
import com.zoffl.android.bot.gateway.schedule.ScheduleWakeLock
import com.zoffl.android.bot.gateway.schedule.ScheduledTask
import com.zoffl.android.bot.gateway.schedule.ScheduledTaskStore
import com.zoffl.android.bot.gateway.schedule.TaskAction
import com.zoffl.android.bot.gateway.schedule.TaskSchedule
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.ScheduleService
import com.zoffl.android.bot.stateful.device.AndroidAdbSetup
import com.zoffl.android.bot.stateful.device.VirtualScreenSettings
import com.zoffl.android.bot.stateful.projects.ProjectChats
import com.zoffl.android.bot.stateful.projects.ProjectLock
import com.zoffl.android.bot.stateful.schedule.ScheduleTasks
import com.zoffl.android.bot.testDeviceControl
import com.zoffl.android.bot.util.Result
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.spyk
import java.time.Instant
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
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
        private val projects = mockk<ProjectChats> {
            coEvery { runScheduledTurn(task.cwd, "Check calendar") } coAnswers {
                executions++
                Result.Success("checked")
            }
        }

        suspend fun seed(): Fixture {
            ScheduledTaskStore(app, mockDispatchers(dispatcher)).save(listOf(task)).assertSuccess()
            return this
        }

        fun schedules(): ScheduleTasks = ScheduleTasks(ScheduledTaskStore(app, mockDispatchers(dispatcher)), alarms, mockDispatchers())

        fun service(schedules: ScheduleTasks): ScheduleService = ScheduleService(
            schedules,
            mockk<AndroidAdbSetup> { coEvery { start() } returns false },
            mockk<VirtualScreenSettings> { coEvery { ensureLoaded() } returns Result.Success(Unit) },
            mockk<DeviceSocketGateway> {
                coEvery { retain() } returns Result.Success(DeviceSocketRetentionId("resume-socket"))
                coEvery { release(any()) } just Runs
            },
            projects,
            mockk(),
            deviceControl,
            ProjectLock(mockDispatchers()),
            ScheduleWakeLock(app),
            mockDispatchers(dispatcher, Dispatchers.Main.immediate),
            mockAppAnalytics(),
            mockCrashReporter(),
        )
    }

    @Test
    fun repeatedActivityResumeKeepsAnAlreadyDueOccurrenceAndExecutesItOnce() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val fixture = Fixture(dispatcher).seed()
        val schedules = fixture.schedules()
        val controller = ServiceController.of(fixture.service(schedules), Intent())
        try {
            controller.create()
            schedules.resume().assertSuccess()
            fixture.now = Instant.parse("2026-01-01T00:01:01Z")

            repeat(2) { schedules.resume().assertSuccess() }

            assertEquals(fixture.task.nextRunAt, fixture.armed.getValue(fixture.task.id))
            controller.get().onStartCommand(dueScheduleIntent(fixture.task), 0, 1)
            runCurrent()
            assertEquals(1, fixture.executions)
            assertEquals("2026-01-01T00:02:00Z", fixture.armed.getValue(fixture.task.id))
            assertNull(schedules.claim(fixture.task.id, fixture.task.generation, fixture.task.nextRunAt!!).assertSuccess())
        } finally {
            controller.destroy()
            runCurrent()
            Dispatchers.resetMain()
        }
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

    @Test
    fun runningScheduledTaskShowsForegroundNotificationWithAppIcon() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val fixture = Fixture(dispatcher).seed()
        val schedules = fixture.schedules()
        val controller = ServiceController.of(fixture.service(schedules), Intent())
        try {
            controller.create()
            val service = controller.get()
            service.onStartCommand(
                Intent().putExtra("id", fixture.task.id).putExtra("generation", fixture.task.generation).putExtra("due", fixture.task.nextRunAt),
                0,
                1,
            )
            val notification = shadowOf(service.getSystemService(NotificationManager::class.java)).getNotification(2)
            assertNotNull(notification)
            assertEquals(R.drawable.ic_notification, notification.smallIcon.resId)
        } finally {
            controller.destroy()
            Dispatchers.resetMain()
        }
    }
}
