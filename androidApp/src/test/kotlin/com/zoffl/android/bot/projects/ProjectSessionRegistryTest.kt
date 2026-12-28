package com.zoffl.android.bot.projects

import com.zoffl.android.bot.fixtures.mockCrashReporter
import com.zoffl.android.bot.fixtures.mockDispatchers
import android.app.Application
import com.zoffl.android.bot.DeviceTestOwners
import com.zoffl.android.bot.gateway.backup.BackupArchive
import com.zoffl.android.bot.gateway.backup.BackupArtifact
import com.zoffl.android.bot.gateway.backup.BackupSftp
import com.zoffl.android.bot.gateway.projects.ProjectStore
import com.zoffl.android.bot.gateway.runtime.AgentHostGateway
import com.zoffl.android.bot.gateway.runtime.ChatPrompt
import com.zoffl.android.bot.gateway.runtime.HostSessionKey
import com.zoffl.android.bot.gateway.settings.BackupConnection
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.backup.ProjectBackup
import com.zoffl.android.bot.stateful.chat.ConversationOrigin
import com.zoffl.android.bot.stateful.projects.ProjectLock
import com.zoffl.android.bot.stateful.AppVisibility
import com.zoffl.android.bot.stateful.projects.ProjectSessionRegistry
import com.zoffl.android.bot.stateful.projects.SessionAvailability
import com.zoffl.android.bot.stateful.projects.SessionLocation
import com.zoffl.android.bot.stateful.settings.BackupSettings
import com.zoffl.android.bot.stateful.settings.BackupSettingsState
import com.zoffl.android.bot.util.Result
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
class ProjectSessionRegistryTest {
    @Test
    fun snapshotAndDeletionExcludeOneAnotherUntilTheOwnerReleasesAdmission() = runTest {
        val lock = ProjectLock(mockDispatchers())
        val registry = registry(testScheduler, lock)
        val first = lock.reserveBackup().assertSuccess()
        registry.beginDeletion("/projects/calendar").assertFailure()
        lock.releaseBackup(first)
        registry.beginDeletion("/projects/calendar").assertSuccess()
        lock.reserveBackup().assertFailure()
        registry.cancelDeletion("/projects/calendar")
        val second = lock.reserveBackup().assertSuccess()
        lock.releaseBackup(first)
        registry.beginDeletion("/projects/calendar").assertFailure()
        lock.releaseBackup(second)
    }

    @Test
    fun cancellingCaptureReleasesSessionsAndProjectChanges() = runTest {
        val lock = ProjectLock(mockDispatchers())
        val registry = registry(testScheduler, lock)
        val location = project("calendar", "/projects/calendar")
        val session = registry.resolve(location).assertSuccess()
        val entered = CompletableDeferred<Unit>()
        val connection = BackupConnection("backup.example.test", "22", "user", "secret", "/archives")
        val settings = mockk<BackupSettings> {
            every { state } returns MutableStateFlow(BackupSettingsState.Loaded(connection))
            coEvery { load() } returns Result.Success(connection)
        }
        val archive = mockk<BackupArchive> {
            coEvery { create() } coAnswers {
                entered.complete(Unit)
                awaitCancellation()
            }
            coEvery { remove(any()) } returns Result.Success(Unit)
        }
        val sftp = mockk<BackupSftp> { coEvery { upload(any(), any()) } returns Result.Success(Unit) }
        val backup = ProjectBackup(settings, lock, registry, archive, sftp, mockDispatchers(), mockCrashReporter())
        val capture = async { backup.run() }
        entered.await()
        try {
            session.send(ChatPrompt("Check calendar", emptyList())).assertFailure()
            registry.resolve(project("notes", "/projects/notes")).assertFailure()
            lock.reserveProjectChange().assertFailure()
        } finally {
            capture.cancel()
            capture.join()
        }
        lock.releaseProjectChange(lock.reserveProjectChange().assertSuccess())
        session.open().assertSuccess()
        val busyArchive = mockk<BackupArchive> {
            coEvery { create() } returns Result.Success(BackupArtifact("backup.zip"))
            coEvery { remove(any()) } returns Result.Success(Unit)
        }
        assertEquals("Bot work is running.", ProjectBackup(settings, lock, registry, busyArchive, sftp, mockDispatchers(), mockCrashReporter()).run().assertFailure())
    }

    @Test
    fun captureRejectsOngoingProjectChangesAndClosingWorkers() = runTest {
        val closing = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val lock = ProjectLock(mockDispatchers())
        val registry = registry(testScheduler, lock) {
            closing.complete(Unit)
            release.await()
            Result.Success(Unit)
        }
        val change = lock.reserveProjectChange().assertSuccess()
        lock.reserveBackup().assertFailure()
        lock.releaseProjectChange(change)
        val location = project("notes", "/projects/notes")
        registry.resolve(location).assertSuccess().open().assertSuccess()
        val unload = async { registry.unloadAll() }
        closing.await()
        try {
            lock.reserveBackup().assertFailure()
        } finally {
            release.complete(Unit)
        }
        unload.await().assertSuccess()
        lock.releaseBackup(lock.reserveBackup().assertSuccess())
    }

    @Test
    fun shutdownWaitsForCaptureToReleaseAnIdleSession() = runTest {
        val lock = ProjectLock(mockDispatchers())
        val registry = registry(testScheduler, lock)
        val location = project("calendar", "/projects/calendar")
        registry.resolve(location).assertSuccess()
        val capture = lock.reserveBackup().assertSuccess()
        val shutdown = async { registry.unloadAll() }
        runCurrent()
        assertFalse(shutdown.isCompleted)
        lock.releaseBackup(capture)
        shutdown.await().assertSuccess()
        assertFalse(registry.state.value.available)
    }

    @Test
    fun overlappingDeletionsBlockOnlyTheirSubtreeAndCancellationReopensIt() = runTest {
        val registry = registry(testScheduler)
        val location = project("report", "/projects/calendar/report")
        val report = registry.resolve(location).assertSuccess()
        val sibling = registry.resolve(project("other", "/projects/calendar-old")).assertSuccess()
        assertSame(report, registry.resolve(location.copy(origin = ConversationOrigin.Scheduled)).assertSuccess())
        assertSame(report, registry.context(location.cwd).assertSuccess())
        assertEquals("The conversation belongs to a different folder.",
            registry.resolve(location.copy(cwd = "/projects/other")).assertFailure())

        registry.beginDeletion("/projects/calendar").assertSuccess()
        runCurrent()
        assertFalse(registry.acceptsDirectory(location.cwd))
        assertTrue(registry.acceptsDirectory("/projects/calendar-old"))
        for (path in listOf("/projects", "/projects/calendar", "/projects/calendar/subfolder")) {
            registry.beginDeletion(path).assertFailure()
        }
        registry.resolve(location).assertFailure()
        assertEquals(SessionAvailability.Deleting, report.state.value.availability)
        assertEquals(SessionAvailability.Open, sibling.state.value.availability)

        registry.cancelDeletion("/projects/calendar")
        runCurrent()
        assertTrue(registry.acceptsDirectory(location.cwd))
        assertSame(report, registry.resolve(location).assertSuccess())
        assertEquals(SessionAvailability.Open, report.state.value.availability)
    }

    @Test
    fun cancellationWhileAWorkerClosesRollsBackRegistryDeletion() = runTest {
        val closing = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val registry = registry(testScheduler) {
            closing.complete(Unit)
            release.await()
            Result.Success(Unit)
        }
        val location = project("calendar", "/projects/calendar")
        val session = registry.resolve(location).assertSuccess()
        session.open().assertSuccess()
        runCurrent()
        val close = async { registry.closeDirectory(location.cwd) }
        closing.await()
        val deletion = async { registry.beginDeletion(location.cwd) }
        try {
            runCurrent()
            assertFalse(registry.acceptsDirectory(location.cwd))
            deletion.cancel()
            runCurrent()
            assertFalse(deletion.isCompleted)
        } finally {
            release.complete(Unit)
        }
        close.await().assertSuccess()
        deletion.join()
        assertTrue(registry.acceptsDirectory(location.cwd))
        assertSame(session, registry.resolve(location).assertSuccess())
        assertEquals(SessionAvailability.Open, session.state.value.availability)
    }

    @Test
    fun closingAndRetiringASubtreeKeepTheFirstWorkerFailureAndLeaveSiblingsOpen() = runTest {
        val registry = registry(testScheduler) { Result.Failure("Could not close $it.") }
        val parent = project("first", "/projects/calendar")
        val child = project("second", "/projects/calendar/report")
        val sibling = project("sibling", "/projects/calendar-old")
        registry.resolve(parent).assertSuccess().open().assertSuccess()
        registry.resolve(child).assertSuccess().open().assertSuccess()
        val unaffected = registry.resolve(sibling).assertSuccess()
        runCurrent()

        registry.beginDeletion(parent.cwd).assertSuccess()
        assertEquals("Could not close first.", registry.closeDirectory(parent.cwd).assertFailure())
        assertEquals("Could not close first.", registry.finishDeletion(parent.cwd).assertFailure())
        runCurrent()
        registry.context(parent.cwd).assertFailure()
        registry.context(child.cwd).assertFailure()
        assertSame(unaffected, registry.context(sibling.cwd).assertSuccess())
        assertTrue(registry.acceptsDirectory(parent.cwd))
        val replacement = registry.resolve(parent).assertSuccess()
        assertEquals(SessionAvailability.Open, replacement.state.value.availability)
    }

    @Test
    fun failedGlobalUnloadClosesAdmissionUntilExplicitReactivation() = runTest {
        val registry = registry(testScheduler) { Result.Failure("Could not close worker.") }
        val location = project("calendar", "/projects/calendar")
        val session = registry.resolve(location).assertSuccess()
        session.open().assertSuccess()
        runCurrent()

        assertEquals("Could not close worker.", registry.unloadAll().assertFailure())
        assertFalse(registry.state.value.available)
        assertFalse(registry.acceptsDirectory(location.cwd))
        registry.beginDeletion(location.cwd).assertFailure()
        registry.resolve(location).assertFailure()
        registry.activate().assertSuccess()

        assertTrue(registry.acceptsDirectory(location.cwd))
        assertSame(session, registry.resolve(location).assertSuccess())
    }

    private fun project(id: String, cwd: String) = SessionLocation(id, cwd, ConversationOrigin.Bot)

    private fun registry(
        scheduler: TestCoroutineScheduler,
        lock: ProjectLock = ProjectLock(mockDispatchers()),
        closeWorker: suspend (String) -> Result<Unit, String> = { Result.Success(Unit) },
    ): ProjectSessionRegistry {
        val dispatcher = StandardTestDispatcher(scheduler)
        val device = DeviceTestOwners(dispatcher).deviceControl
        val owners = mutableMapOf<HostSessionKey, String>()
        val ids = mutableMapOf<HostSessionKey, String>()
        var nextKey = 0L
        val host = mockk<AgentHostGateway> {
            coEvery { openSession(any(), any(), any(), any(), any()) } coAnswers {
                val worker = HostSessionKey(++nextKey)
                ids[worker] = firstArg()
                owners[worker] = thirdArg()
                Result.Success(worker)
            }
            every { send(any(), any()) } returns Result.Success(Unit)
            every { events(any()) } returns flow { awaitCancellation() }
            every { closeSession(any()) } just Runs
            coEvery { awaitClosed(any()) } coAnswers {
                val worker = firstArg<HostSessionKey>()
                owners.remove(worker)
                closeWorker(ids.getValue(worker))
            }
        }
        val store = mockk<ProjectStore> { coEvery { readInstructions(any()) } returns Result.Success(null) }
        return ProjectSessionRegistry(host, device, store, mockDispatchers(dispatcher), lock, AppVisibility(mockDispatchers(dispatcher)))
    }
}
