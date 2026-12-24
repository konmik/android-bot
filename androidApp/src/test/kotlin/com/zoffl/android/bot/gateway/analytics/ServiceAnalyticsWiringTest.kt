package com.zoffl.android.bot.gateway.analytics

import android.app.Application
import android.content.Intent
import com.zoffl.android.bot.AdbPairingService
import com.zoffl.android.bot.ScheduleService
import com.zoffl.android.bot.fixtures.mockAdbAuthorizationTimeout
import com.zoffl.android.bot.fixtures.mockAdbConnection
import com.zoffl.android.bot.fixtures.mockAnalyticsTracker
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.gateway.device.IncomingDeviceOperation
import com.zoffl.android.bot.gateway.device.IncomingDeviceRequest
import com.zoffl.android.bot.gateway.schedule.AndroidScheduleAlarms
import com.zoffl.android.bot.gateway.schedule.ScheduleWakeLock
import com.zoffl.android.bot.gateway.schedule.ScheduledTask
import com.zoffl.android.bot.gateway.schedule.ScheduledTaskStore
import com.zoffl.android.bot.gateway.schedule.TaskAction
import com.zoffl.android.bot.gateway.schedule.TaskRun
import com.zoffl.android.bot.gateway.schedule.TaskSchedule
import com.zoffl.android.bot.gateway.schedule.WakeLockTicket
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.service.device.DeviceCommandRouter
import com.zoffl.android.bot.service.device.DeviceSocketServer
import com.zoffl.android.bot.stateful.device.AdbAuthorizationTimeoutState
import com.zoffl.android.bot.stateful.device.AdbConnectionState
import com.zoffl.android.bot.stateful.device.AdbPairing
import com.zoffl.android.bot.stateful.device.AdbSetupState
import com.zoffl.android.bot.stateful.device.AdbSetupStatusKind
import com.zoffl.android.bot.stateful.device.AndroidAdbSetup
import com.zoffl.android.bot.stateful.device.AndroidDeviceControl
import com.zoffl.android.bot.stateful.device.DeviceOwnerContext
import com.zoffl.android.bot.stateful.device.PairingStatus
import com.zoffl.android.bot.stateful.device.VirtualScreenSettings
import com.zoffl.android.bot.stateful.projects.Project
import com.zoffl.android.bot.stateful.projects.ProjectChats
import com.zoffl.android.bot.stateful.projects.ProjectSessionRegistry
import com.zoffl.android.bot.stateful.schedule.AddedScheduledTask
import com.zoffl.android.bot.stateful.schedule.ScheduleState
import com.zoffl.android.bot.stateful.schedule.ScheduleTasks
import com.zoffl.android.bot.stateful.schedule.TaskReference
import com.zoffl.android.bot.util.Result
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ServiceAnalyticsWiringTest {
    @Test
    fun deviceCommandRouterTracksMutationsAndSkipsDuplicatesAndNoOps() = runTest {
        val tracker = mockAnalyticsTracker()
        val now = Instant.parse("2026-01-01T00:00:00Z")
        val future = "2026-01-01T00:05:00Z"
        val projects = mockk<ProjectChats> {
            coEvery { create("Alpha", "alpha") } returns Result.Success(Project("Alpha", "alpha"))
            coEvery { create("Bad", "bad") } returns Result.Failure("Invalid")
            coEvery { delete("alpha") } returns Result.Success(Unit)
            coEvery { delete("missing") } returns Result.Failure("Missing")
        }
        val taskId = UUID.randomUUID().toString()
        val missingId = UUID.randomUUID().toString()
        val createdTask = ScheduledTask(
            id = taskId,
            name = "Task",
            schedule = TaskSchedule.At(future),
            action = TaskAction.Pi("Hi"),
            cwd = "/workspace",
            timeoutSeconds = 60,
            generation = "gen",
            requestId = "dup",
            nextRunAt = future,
        )
        val schedules = mockk<ScheduleTasks> {
            coEvery { tasks() } returns Result.Success(emptyList())
            coEvery { add(any(), any(), any(), any(), any(), any(), any()) } returnsMany listOf(
                Result.Success(AddedScheduledTask(createdTask, created = true)),
                Result.Success(AddedScheduledTask(createdTask, created = false)),
            )
            coEvery { cancel(taskId) } returnsMany listOf(Result.Success(true), Result.Success(false))
            coEvery { delete(taskId) } returnsMany listOf(Result.Success(true), Result.Success(false))
            coEvery { delete(missingId) } returns Result.Failure("Not found")
        }
        val alarms = mockk<AndroidScheduleAlarms> { every { currentTime() } returns now }
        val conversations = mockk<ProjectSessionRegistry> { every { acceptsDirectory(any()) } returns true }
        val device = mockk<AndroidDeviceControl> {
            coEvery { ownerContext("owner") } returns Result.Success(DeviceOwnerContext(DisplayPolicy.PhysicalAllowed, "/workspace"))
        }
        val router = DeviceCommandRouter(mockk(), mockk(), projects, schedules, alarms, conversations, device, mockk(), tracker)

        router.execute(IncomingDeviceRequest("r1", "owner", 1000, IncomingDeviceOperation.CreateProject("Alpha", "alpha"))).assertSuccess()
        router.execute(IncomingDeviceRequest("r2", "owner", 1000, IncomingDeviceOperation.CreateProject("Bad", "bad"))).assertFailure()
        router.execute(IncomingDeviceRequest("r3", "owner", 1000, IncomingDeviceOperation.DeleteProject("alpha"))).assertSuccess()
        router.execute(IncomingDeviceRequest("r4", "owner", 1000, IncomingDeviceOperation.DeleteProject("missing"))).assertFailure()

        val addArgs = IncomingDeviceOperation.ScheduleAddArgs("/workspace", future, null, null, TaskAction.Pi("Hi"), 60, "Task")
        router.execute(IncomingDeviceRequest("dup", "owner", 1000, IncomingDeviceOperation.ScheduleAdd(Result.Success(addArgs)))).assertSuccess()
        router.execute(IncomingDeviceRequest("dup", "owner", 1000, IncomingDeviceOperation.ScheduleAdd(Result.Success(addArgs)))).assertSuccess()

        val ref = TaskReference.encode(taskId)
        router.execute(IncomingDeviceRequest("r5", "owner", 1000, IncomingDeviceOperation.ScheduleCancel(ref))).assertSuccess()
        router.execute(IncomingDeviceRequest("r5b", "owner", 1000, IncomingDeviceOperation.ScheduleCancel(ref))).assertSuccess()
        router.execute(IncomingDeviceRequest("r6", "owner", 1000, IncomingDeviceOperation.ScheduleDelete(ref))).assertSuccess()
        router.execute(IncomingDeviceRequest("r6b", "owner", 1000, IncomingDeviceOperation.ScheduleDelete(ref))).assertSuccess()
        router.execute(IncomingDeviceRequest("r7", "owner", 1000, IncomingDeviceOperation.ScheduleDelete(TaskReference.encode(missingId)))).assertFailure()

        verify(exactly = 1) { tracker.trackBotCreated() }
        verify(exactly = 1) { tracker.trackBotDeleted() }
        verify(exactly = 1) { tracker.trackScheduledTaskCreated(TaskSchedule.At(future), TaskAction.Pi("Hi")) }
        verify(exactly = 1) { tracker.trackScheduledTaskCancelled() }
        verify(exactly = 1) { tracker.trackScheduledTaskDeleted() }
    }

    @Test
    fun scheduleTasksReportsExactChangeFlagsForAddCancelDeleteAndFinish() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val now = Instant.parse("2026-01-01T00:00:00Z")
        var currentTime = now
        val saved = mutableListOf<ScheduledTask>()
        val store = mockk<ScheduledTaskStore> {
            coEvery { load() } answers { Result.Success(saved.toList()) }
            coEvery { save(any()) } answers {
                saved.clear()
                saved.addAll(firstArg<List<ScheduledTask>>())
                Result.Success(Unit)
            }
        }
        val alarms = mockk<AndroidScheduleAlarms> {
            every { currentTime() } answers { currentTime }
            coEvery { canSchedule() } returns Result.Success(true)
            coEvery { arm(any(), any(), any(), any()) } returns Result.Success(Unit)
            coEvery { cancel(any(), any(), any()) } returns Result.Success(Unit)
        }
        val schedules = ScheduleTasks(store, alarms, mockDispatchers(dispatcher))
        val due = now.plusSeconds(60)
        val schedule = TaskSchedule.At(due.toString())

        val firstAdd = schedules.add("req-1", "Task", schedule, TaskAction.Pi("Run"), "/workspace", 60, due).assertSuccess()
        assertTrue(firstAdd.created)
        val duplicateAdd = schedules.add("req-1", "Task", schedule, TaskAction.Pi("Run"), "/workspace", 60, due).assertSuccess()
        assertFalse(duplicateAdd.created)
        assertEquals(firstAdd.task, duplicateAdd.task)

        assertFalse(schedules.finish(firstAdd.task, "completed").assertSuccess())
        currentTime = due
        val claimed = requireNotNull(schedules.claim(firstAdd.task.id, firstAdd.task.generation, due.toString()).assertSuccess())
        assertTrue(schedules.finish(claimed, "completed", "ok").assertSuccess())
        assertFalse(schedules.finish(claimed, "completed", "duplicate").assertSuccess())

        assertFalse(schedules.cancel("missing").assertSuccess())
        assertTrue(schedules.cancel(firstAdd.task.id).assertSuccess())
        assertFalse(schedules.cancel(firstAdd.task.id).assertSuccess())

        assertFalse(schedules.delete("missing").assertSuccess())
        assertTrue(schedules.delete(firstAdd.task.id).assertSuccess())
        assertFalse(schedules.delete(firstAdd.task.id).assertSuccess())
    }

    @Test
    fun scheduleServiceTracksFinishedOnlyWhenFinishTransitionsAndOnInterrupt() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val tracker = mockAnalyticsTracker()
        val task = ScheduledTask(
            id = "t1",
            name = "Task",
            schedule = TaskSchedule.At("2026-01-01T00:05:00Z"),
            action = TaskAction.Pi("Run"),
            cwd = "/workspace",
            timeoutSeconds = 10,
            generation = "g1",
            requestId = "req",
            nextRunAt = "2026-01-01T00:05:00Z",
            lastRun = TaskRun("run1", "2026-01-01T00:05:00Z", "2026-01-01T00:05:00Z"),
        )
        val scheduleState = MutableStateFlow<ScheduleState>(ScheduleState.Ready(mapOf(task.id to task)))
        var finishResult: Result<Boolean, String> = Result.Success(true)
        val schedules = mockk<ScheduleTasks> {
            every { state } returns scheduleState
            coEvery { claim("t1", "g1", "2026-01-01T00:05:00Z") } returns Result.Success(task)
            coEvery { requireActive(task) } returns Result.Success(task)
            coEvery { finish(task, any(), any(), any()) } coAnswers { finishResult }
        }
        var turnAction: suspend () -> Result<String, String> = { Result.Success("done") }
        val projects = mockk<ProjectChats> {
            coEvery { runScheduledTurn("/workspace", "Run") } coAnswers { turnAction() }
        }
        val wakeLock = mockk<ScheduleWakeLock> {
            every { acquire(any()) } returns WakeLockTicket(1L)
            every { release(any()) } just Runs
        }
        val controller = ServiceController.of(
            ScheduleService(
                schedules,
                mockk<AndroidAdbSetup> { coEvery { start() } returns false },
                mockk<VirtualScreenSettings> { coEvery { ensureLoaded() } just Runs },
                mockk<DeviceSocketServer> { coEvery { start() } returns Result.Success(Unit) },
                projects,
                mockk(),
                mockk(),
                mockk(),
                wakeLock,
                tracker,
                mockDispatchers(dispatcher, dispatcher, dispatcher),
            ),
            Intent(),
        )
        try {
            controller.create()
            val trigger = Intent().putExtra("id", "t1").putExtra("generation", "g1").putExtra("due", "2026-01-01T00:05:00Z")

            controller.get().onStartCommand(trigger, 0, 1)
            runCurrent()

            turnAction = { Result.Failure("Run failed") }
            controller.get().onStartCommand(trigger, 0, 2)
            runCurrent()

            turnAction = { throw IllegalStateException("Crash") }
            controller.get().onStartCommand(trigger, 0, 3)
            runCurrent()

            finishResult = Result.Success(false)
            turnAction = { Result.Success("noop") }
            controller.get().onStartCommand(trigger, 0, 4)
            runCurrent()

            finishResult = Result.Failure("Persist failed")
            turnAction = { Result.Success("ignored") }
            controller.get().onStartCommand(trigger, 0, 5)
            runCurrent()

            val interruptGate = CompletableDeferred<Unit>()
            finishResult = Result.Success(true)
            turnAction = {
                interruptGate.await()
                Result.Success("late")
            }
            controller.get().onStartCommand(trigger, 0, 6)
            runCurrent()
            scheduleState.value = ScheduleState.Ready(emptyMap())
            runCurrent()

            verify(exactly = 1) { tracker.trackScheduledTaskFinished(task.action, "completed") }
            verify(exactly = 2) { tracker.trackScheduledTaskFinished(task.action, "failed") }
            verify(exactly = 1) { tracker.trackScheduledTaskFinished(task.action, "interrupted") }
        } finally {
            controller.destroy()
            runCurrent()
        }
    }

    @Test
    fun adbPairingEmitsCompletionOnceAndServiceTracksWithoutSuspendingStop() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val connectionState = MutableStateFlow<AdbConnectionState>(AdbConnectionState.Disconnected())
        val setupState = MutableStateFlow(AdbSetupState())
        val timeoutState = MutableStateFlow(AdbAuthorizationTimeoutState(disabled = false))
        val setup = mockk<AndroidAdbSetup> {
            every { state } returns setupState
            coEvery { start() } returns false
        }
        val pairing = AdbPairing(
            mockAdbConnection(connectionState),
            setup,
            mockAdbAuthorizationTimeout(timeoutState),
            mockDispatchers(dispatcher),
        )
        val emitted = mutableListOf<Unit>()
        val collector = launch(dispatcher) { pairing.completions.collect { emitted.add(it) } }
        runCurrent()

        val cancelledToken = pairing.prepareAttempt()
        assertTrue(pairing.start(cancelledToken))
        pairing.cancel(cancelledToken)
        runCurrent()
        assertEquals(0, emitted.size)

        val token = pairing.prepareAttempt()
        assertTrue(pairing.start(token))
        connectionState.value = AdbConnectionState.Connected()
        runCurrent()
        assertEquals(0, emitted.size)
        timeoutState.value = AdbAuthorizationTimeoutState(disabled = true)
        runCurrent()
        assertEquals(1, emitted.size)

        setupState.value = AdbSetupState(setupGeneration = 2L)
        runCurrent()
        assertEquals(1, emitted.size)
        collector.cancel()

        val tracker = mockAnalyticsTracker()
        val pairingState = MutableStateFlow<PairingStatus>(PairingStatus.Ready())
        val completions = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
        val mockPairing = mockk<AdbPairing> {
            every { state } returns pairingState
            every { this@mockk.completions } returns completions
        }
        val controller = ServiceController.of(
            AdbPairingService(mockPairing, setup, tracker, mockDispatchers(dispatcher, dispatcher, dispatcher)),
            Intent(),
        )
        try {
            controller.create()
            runCurrent()
            pairingState.value = PairingStatus.Waiting("t1", null, true, AdbSetupStatusKind.Info)
            runCurrent()
            completions.tryEmit(Unit)
            pairingState.value = PairingStatus.Finished(null, true, AdbSetupStatusKind.Success)
            runCurrent()

            assertTrue(shadowOf(controller.get()).isStoppedBySelf)
            verify(exactly = 1) { tracker.trackDeviceControlConnected() }
        } finally {
            controller.destroy()
            runCurrent()
        }
    }
}
