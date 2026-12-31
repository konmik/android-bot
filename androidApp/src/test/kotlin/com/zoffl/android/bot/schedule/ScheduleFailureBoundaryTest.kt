package com.zoffl.android.bot.schedule

import android.app.Application
import android.app.Service
import android.content.Intent
import com.zoffl.android.bot.fixtures.releaseAtomicFileMocks
import com.zoffl.android.bot.fixtures.replaceAtomicFileWrites
import com.zoffl.android.bot.gateway.device.DeviceSocketGateway
import com.zoffl.android.bot.gateway.device.DeviceSocketRetentionId
import com.zoffl.android.bot.gateway.runtime.CommandOutput
import com.zoffl.android.bot.gateway.schedule.TaskRun
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.ScheduleService
import com.zoffl.android.bot.stateful.device.AdbSetupState
import com.zoffl.android.bot.stateful.device.AndroidAdbSetup
import com.zoffl.android.bot.stateful.device.VirtualScreenSettings
import com.zoffl.android.bot.stateful.schedule.ScheduleTasks
import com.zoffl.android.bot.stateful.schedule.TaskReference
import com.zoffl.android.bot.util.Result
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import java.io.File
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class, sdk = [34])
@OptIn(ExperimentalCoroutinesApi::class)
class ScheduleFailureBoundaryTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun mockAtomicFileWrites() = replaceAtomicFileWrites()

        @JvmStatic
        @AfterClass
        fun unmockAtomicFileWrites() = releaseAtomicFileMocks()
    }

    @get:Rule val temporary = TemporaryFolder()

    private suspend fun TestScope.withService(
        setup: AndroidAdbSetup = mockk {
            every { state } returns MutableStateFlow(AdbSetupState(enabled = true, started = true))
            coEvery { start() } returns false
            coEvery { awaitConnection() } returns Result.Success(Unit)
        },
        virtualScreenSettings: VirtualScreenSettings = mockk { coEvery { ensureLoaded() } returns Result.Success(Unit) },
        socketGateway: DeviceSocketGateway = mockk {
            coEvery { retain() } returns Result.Success(DeviceSocketRetentionId("test-socket"))
            coEvery { release(any()) } just Runs
        },
        action: suspend (ScheduleTestFixture, ScheduleTasks, ScheduleService) -> Unit,
    ) = withScheduleService(temporary.newFolder(), setup, virtualScreenSettings, socketGateway, action)

    @Test
    fun compactReferencesSurviveReloadAndPreserveStoredIdentities() = runTest {
        val fixture = ScheduleTestFixture(temporary.newFolder(), StandardTestDispatcher(testScheduler))
        val first = fixture.schedules()
        val created = fixture.add(first).assertSuccess().getValue("task").jsonObject
        val reference = created.getValue("id").jsonPrimitive.content
        assertTrue(reference.matches(Regex("[A-Za-z0-9_-]{22}")))
        val stored = fixture.task(first)
        assertEquals(stored.id, UUID.fromString(stored.id).toString())
        assertEquals(stored.id, TaskReference.decode(reference))
        assertEquals(created, fixture.add(first).assertSuccess().getValue("task"))
        val reopened = fixture.schedules()
        assertEquals(created, fixture.list(reopened).single())
        assertEquals(created, fixture.add(reopened).assertSuccess().getValue("task"))
        assertEquals(stored, fixture.task(reopened))
        repeat(2) {
            val cancelled = fixture.command(reopened, "cancel", buildJsonObject { put("operation", "cancel"); put("id", reference) }).assertSuccess()
            assertEquals(reference, cancelled.getValue("id").jsonPrimitive.content)
            assertEquals("cancelled", fixture.task(reopened).status)
            assertEquals(stored.id, fixture.task(reopened).id)
        }
        repeat(2) {
            fixture.command(reopened, "delete", buildJsonObject { put("operation", "delete"); put("id", reference) }).assertSuccess()
            assertTrue(fixture.list(reopened).isEmpty())
        }
    }

    @Test
    fun malformedReferencesCannotChangeStoredTasks() = runTest {
        val fixture = ScheduleTestFixture(temporary.newFolder(), StandardTestDispatcher(testScheduler))
        val schedules = fixture.schedules()
        fixture.add(schedules).assertSuccess()
        val file = File(fixture.root, "scheduled-tasks.json")
        val before = file.readText()
        val id = fixture.task(schedules).id
        val reference = TaskReference.encode(id)
        val malformed = listOf("", id, reference.dropLast(1), reference + "=", " " + reference, "/".repeat(22), "A".repeat(21) + "B")
        for (operation in listOf("cancel", "delete")) for (value in malformed) {
            assertEquals("invalid_arguments", fixture.command(schedules, "invalid", buildJsonObject { put("operation", operation); put("id", value) }).assertFailure().code)
            assertEquals(before, file.readText())
        }
    }

    @Test
    fun taskHistoryProjectionOmitsInternalIdentities() = runTest {
        val fixture = ScheduleTestFixture(temporary.newFolder(), StandardTestDispatcher(testScheduler))
        val schedules = fixture.schedules()
        fixture.add(schedules).assertSuccess()
        val original = fixture.task(schedules)
        val run = TaskRun(UUID.randomUUID().toString(), "2026-01-01T00:00:00Z", "2026-01-01T00:00:00Z",
            status = "completed", finishedAt = "2026-01-01T00:00:01Z", output = "result", error = "failure")
        val stored = original.copy(lastRun = run, priorRuns = listOf(run.copy(id = UUID.randomUUID().toString())))
        fixture.store.save(listOf(stored)).assertSuccess()
        val reopened = fixture.schedules()
        val task = fixture.list(reopened).single().jsonObject
        assertEquals(setOf("id", "name", "schedule", "action", "cwd", "timeoutSeconds", "status", "nextRunAt", "lastRun", "priorRuns"), task.keys)
        val fields = setOf("due", "startedAt", "status", "finishedAt", "output", "error")
        assertEquals(fields, task.getValue("lastRun").jsonObject.keys)
        assertEquals(fields, task.getValue("priorRuns").jsonArray.single().jsonObject.keys)
        assertEquals("result", task.getValue("lastRun").jsonObject.getValue("output").jsonPrimitive.content)
        assertEquals(stored, fixture.task(reopened))
    }

    @Test
    fun incompleteServiceTriggersStopWithoutExecutingATask() = runTest {
        for (intent in listOf(null, Intent(), Intent().putExtra("id", "task"),
            Intent().putExtra("id", "task").putExtra("generation", "generation"))) {
            withService { fixture, _, service ->
                assertNull(service.onBind(Intent()))
                assertEquals(Service.START_NOT_STICKY, service.onStartCommand(intent, 0, 1))
                runCurrent()
                assertTrue(shadowOf(service).isStoppedBySelf)
                assertEquals(0, fixture.executions)
            }
        }
    }

    @Test
    fun serviceClaimFailureStopsWithoutExecutingOrChangingTheTask() = runTest {
        withService { fixture, schedules, service ->
            fixture.add(schedules).assertSuccess()
            val task = fixture.task(schedules)
            fixture.now = Instant.parse(checkNotNull(task.nextRunAt))
            val blocker = File(fixture.root, "scheduled-tasks.json.new").apply { if (exists()) check(delete()); check(mkdir()) }
            val child = File(blocker, "block").apply { writeText("Occupied temporary output") }
            try {
                service.onStartCommand(dueScheduleIntent(task), 0, 1)
                runCurrent()
                assertEquals(0, fixture.executions)
                assertEquals(task, fixture.task(schedules))
                assertTrue(shadowOf(service).isStoppedBySelf)
            } finally { check(child.delete()); check(blocker.delete()) }
        }
    }

    @Test
    fun incompleteDeliveryCannotStopAnEarlierAcceptedRun() = runTest {
        withService { fixture, schedules, service ->
            val completion = CompletableDeferred<Result<String?, String>>()
            fixture.runPrompt = { completion.await() }
            fixture.add(schedules).assertSuccess()
            val task = fixture.task(schedules)
            fixture.now = Instant.parse(checkNotNull(task.nextRunAt))
            service.onStartCommand(dueScheduleIntent(task), 0, 1)
            runCurrent()
            assertEquals("running", fixture.task(schedules).lastRun?.status)

            service.onStartCommand(Intent(), 0, 2)
            runCurrent()
            assertFalse(shadowOf(service).isStoppedBySelf)

            completion.complete(Result.Success("Done"))
            runCurrent()
            assertEquals("Done", fixture.task(schedules).lastRun?.output)
            assertTrue(shadowOf(service).isStoppedBySelf)
        }
    }

    @Test
    fun unexpectedTaskExceptionsAreRecordedAndTheServiceStops() = runTest {
        for (message in listOf(null, "Agent connection failed")) {
            withService { fixture, schedules, service ->
                fixture.runPrompt = { throw IllegalStateException(message) }
                fixture.add(schedules).assertSuccess()
                val task = fixture.task(schedules)
                fixture.now = Instant.parse(checkNotNull(task.nextRunAt))
                service.onStartCommand(dueScheduleIntent(task), 0, 1)
                runCurrent()
                val finished = fixture.task(schedules)
                assertEquals("failed", finished.lastRun?.status)
                assertEquals(message ?: "The task failed.", finished.lastRun?.error)
                assertEquals(1, fixture.executions)
                assertTrue(shadowOf(service).isStoppedBySelf)
            }
        }
    }

    @Test
    fun serviceTimeoutRecordsFailureAndReleasesTheService() = runTest {
        withService { fixture, schedules, service ->
            fixture.runPrompt = { awaitCancellation() }
            fixture.add(schedules).assertSuccess()
            val task = fixture.task(schedules)
            fixture.now = Instant.parse(checkNotNull(task.nextRunAt))
            service.onStartCommand(dueScheduleIntent(task), 0, 1)
            runCurrent()
            assertEquals("running", fixture.task(schedules).lastRun?.status)
            advanceTimeBy(task.timeoutSeconds * 1000)
            runCurrent()
            assertEquals("failed", fixture.task(schedules).lastRun?.status)
            assertEquals("The task exceeded its ${task.timeoutSeconds} second timeout.", fixture.task(schedules).lastRun?.error)
            assertTrue(shadowOf(service).isStoppedBySelf)
        }
    }

    @Test
    fun scheduledIntentConnectionWaitUsesTheTaskDeadline() = runTest {
        val setup = mockk<AndroidAdbSetup> {
            every { state } returns MutableStateFlow(AdbSetupState(enabled = true, started = true))
            coEvery { start() } returns true
            coEvery { awaitConnection() } coAnswers { awaitCancellation() }
        }
        withService(setup) { fixture, schedules, service ->
            fixture.addIntent(schedules).assertSuccess()
            val task = fixture.task(schedules)
            fixture.now = Instant.parse(checkNotNull(task.nextRunAt))
            service.onStartCommand(dueScheduleIntent(task), 0, 1)
            runCurrent()
            assertEquals("running", fixture.task(schedules).lastRun?.status)
            advanceTimeBy(1000)
            runCurrent()
            assertEquals("failed", fixture.task(schedules).lastRun?.status)
            assertEquals("The task exceeded its 1 second timeout.", fixture.task(schedules).lastRun?.error)
            assertTrue(shadowOf(service).isStoppedBySelf)
        }
    }

    @Test
    fun disabledDebuggingFailsScheduledIntentWithoutWaitingForTimeout() = runTest {
        val message = "Connect Android debugging in Settings to use device control."
        val setup = mockk<AndroidAdbSetup> {
            every { state } returns MutableStateFlow(AdbSetupState(enabled = false, started = true))
            coEvery { start() } returns false
            coEvery { awaitConnection() } returns Result.Failure(message)
        }
        withService(setup) { fixture, schedules, service ->
            fixture.addIntent(schedules).assertSuccess()
            val task = fixture.task(schedules)
            fixture.now = Instant.parse(checkNotNull(task.nextRunAt))
            service.onStartCommand(dueScheduleIntent(task), 0, 1)
            runCurrent()
            assertEquals("failed", fixture.task(schedules).lastRun?.status)
            assertEquals(message, fixture.task(schedules).lastRun?.error)
            assertTrue(shadowOf(service).isStoppedBySelf)
        }
    }

    @Test
    fun coldStartScheduledIntentStartsAdbSetupBeforeWaitingForConnection() = runTest {
        val setupState = MutableStateFlow(AdbSetupState(enabled = false, started = false))
        var loaded = false
        val setup = mockk<AndroidAdbSetup> {
            every { state } returns setupState
            coEvery { start() } answers {
                setupState.value = AdbSetupState(enabled = false, started = true)
                false
            }
            coEvery { awaitConnection() } answers {
                if (!setupState.value.started) Result.Failure("Device control has not started.")
                else Result.Failure("Connect Android debugging in Settings to use device control.")
            }
        }
        val virtualScreenSettings = mockk<VirtualScreenSettings> {
            coEvery { ensureLoaded() } answers { loaded = true; Result.Success(Unit) }
        }
        withService(setup, virtualScreenSettings) { fixture, schedules, service ->
            fixture.addIntent(schedules).assertSuccess()
            val task = fixture.task(schedules)
            fixture.now = Instant.parse(checkNotNull(task.nextRunAt))
            service.onStartCommand(dueScheduleIntent(task), 0, 1)
            runCurrent()
            assertTrue(setupState.value.started)
            assertTrue(loaded)
            assertEquals("Connect Android debugging in Settings to use device control.", fixture.task(schedules).lastRun?.error)
        }
    }

    @Test
    fun coldStartScheduledPiStartsDeviceBridgeAndSetupBeforeRunning() = runTest {
        val events = mutableListOf<String>()
        val setup = mockk<AndroidAdbSetup> {
            coEvery { start() } answers {
                events.add("adb")
                true
            }
        }
        val virtualScreenSettings = mockk<VirtualScreenSettings> {
            coEvery { ensureLoaded() } answers { events.add("virtual-screen"); Result.Success(Unit) }
        }
        val retention = DeviceSocketRetentionId("pi-socket")
        val socketGateway = mockk<DeviceSocketGateway> {
            coEvery { retain() } answers {
                events.add("socket")
                Result.Success(retention)
            }
            coEvery { release(any()) } just Runs
        }
        withService(setup = setup, virtualScreenSettings = virtualScreenSettings, socketGateway = socketGateway) { fixture, schedules, service ->
            fixture.runPrompt = {
                events.add("pi")
                Result.Success("Alarms updated")
            }
            fixture.add(schedules).assertSuccess()
            val task = fixture.task(schedules)
            fixture.now = Instant.parse(checkNotNull(task.nextRunAt))
            service.onStartCommand(dueScheduleIntent(task), 0, 1)
            runCurrent()
            assertEquals(listOf("adb", "virtual-screen", "socket", "pi"), events)
            assertEquals("completed", fixture.task(schedules).lastRun?.status)
            assertEquals("Alarms updated", fixture.task(schedules).lastRun?.output)
            coVerify(exactly = 1) { socketGateway.release(retention) }
        }
    }

    @Test
    fun scheduledPiAndShellFailBeforeRunningWhenDeviceSocketCannotStart() = runTest {
        val socketGateway = mockk<DeviceSocketGateway> {
            coEvery { retain() } returns Result.Failure("Could not start the device control socket.")
            coEvery { release(any()) } just Runs
        }
        withService(socketGateway = socketGateway) { fixture, schedules, service ->
            fixture.add(schedules).assertSuccess()
            val piTask = fixture.task(schedules)
            fixture.now = Instant.parse(checkNotNull(piTask.nextRunAt))
            service.onStartCommand(dueScheduleIntent(piTask), 0, 1)
            runCurrent()
            assertEquals(0, fixture.executions)
            assertEquals("failed", fixture.task(schedules).lastRun?.status)
            assertEquals("Could not start the device control socket.", fixture.task(schedules).lastRun?.error)
            coVerify(exactly = 0) { socketGateway.release(any()) }
        }
        withService(socketGateway = socketGateway) { fixture, schedules, service ->
            fixture.addShell(schedules).assertSuccess()
            val shellTask = fixture.task(schedules)
            fixture.now = Instant.parse(checkNotNull(shellTask.nextRunAt))
            service.onStartCommand(dueScheduleIntent(shellTask), 0, 1)
            runCurrent()
            coVerify(exactly = 0) { fixture.launcher.runShell(any(), any(), any(), any(), any()) }
            assertEquals("failed", fixture.task(schedules).lastRun?.status)
            assertEquals("Could not start the device control socket.", fixture.task(schedules).lastRun?.error)
            coVerify(exactly = 0) { socketGateway.release(any()) }
        }
    }

    @Test
    fun coldStartScheduledShellStartsDeviceBridgeAndSetupBeforeRunning() = runTest {
        val events = mutableListOf<String>()
        val setup = mockk<AndroidAdbSetup> {
            coEvery { start() } answers {
                events.add("adb")
                true
            }
        }
        val virtualScreenSettings = mockk<VirtualScreenSettings> {
            coEvery { ensureLoaded() } answers { events.add("virtual-screen"); Result.Success(Unit) }
        }
        val retention = DeviceSocketRetentionId("shell-socket")
        val socketGateway = mockk<DeviceSocketGateway> {
            coEvery { retain() } answers {
                events.add("socket")
                Result.Success(retention)
            }
            coEvery { release(any()) } just Runs
        }
        withService(setup = setup, virtualScreenSettings = virtualScreenSettings, socketGateway = socketGateway) { fixture, schedules, service ->
            coEvery { fixture.launcher.runShell(any(), any(), any(), any(), any()) } coAnswers {
                events.add("shell")
                Result.Success(CommandOutput(0, "ok", ""))
            }
            fixture.addShell(schedules).assertSuccess()
            val task = fixture.task(schedules)
            fixture.now = Instant.parse(checkNotNull(task.nextRunAt))
            service.onStartCommand(dueScheduleIntent(task), 0, 1)
            runCurrent()
            assertEquals(listOf("adb", "virtual-screen", "socket", "shell"), events)
            assertEquals("completed", fixture.task(schedules).lastRun?.status)
            assertEquals("ok", fixture.task(schedules).lastRun?.output)
            coVerify(exactly = 1) { socketGateway.release(retention) }
        }
    }

    @Test
    fun innerTimeoutCancellationIsNotReportedAsTaskTimeout() = runTest {
        withService { fixture, schedules, service ->
            fixture.runPrompt = {
                withTimeout(100) { awaitCancellation() }
            }
            fixture.add(schedules).assertSuccess()
            val task = fixture.task(schedules)
            fixture.now = Instant.parse(checkNotNull(task.nextRunAt))
            service.onStartCommand(dueScheduleIntent(task), 0, 1)
            runCurrent()
            advanceTimeBy(100)
            runCurrent()
            assertEquals("interrupted", fixture.task(schedules).lastRun?.status)
            assertEquals("The task was stopped.", fixture.task(schedules).lastRun?.error)
            assertTrue(shadowOf(service).isStoppedBySelf)
        }
    }

    @Test
    fun cancellingARunningTaskStopsItsExecutionViaWatcher() = runTest {
        withService { fixture, schedules, service ->
            var promptCancelled = false
            fixture.runPrompt = {
                try {
                    awaitCancellation()
                } finally {
                    promptCancelled = true
                }
            }
            fixture.add(schedules).assertSuccess()
            val task = fixture.task(schedules)
            fixture.now = Instant.parse(checkNotNull(task.nextRunAt))
            service.onStartCommand(dueScheduleIntent(task), 0, 1)
            runCurrent()
            assertEquals("running", fixture.task(schedules).lastRun?.status)
            schedules.cancel(task.id).assertSuccess()
            runCurrent()
            assertTrue(promptCancelled)
            assertEquals("cancelled", fixture.task(schedules).lastRun?.status)
            assertTrue(shadowOf(service).isStoppedBySelf)
        }
    }
}
