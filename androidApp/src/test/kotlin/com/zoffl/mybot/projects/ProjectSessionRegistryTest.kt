package com.zoffl.mybot.projects

import com.zoffl.mybot.stateful.chat.ConversationSessionFactory
import android.app.Application
import com.zoffl.mybot.DeviceTestOwners
import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import com.zoffl.mybot.gateway.runtime.AgentWorkerId
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.stateful.chat.ChatPrompt
import com.zoffl.mybot.stateful.chat.ConversationOrigin
import com.zoffl.mybot.stateful.projects.ProjectSessionRegistry
import com.zoffl.mybot.stateful.projects.SessionAvailability
import com.zoffl.mybot.stateful.projects.SessionLocation
import com.zoffl.mybot.util.Result
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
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
        val registry = registry(testScheduler)
        val first = registry.reserveBackup().assertSuccess()
        registry.beginDeletion("/projects/calendar").assertFailure()
        registry.releaseBackup(first)
        registry.beginDeletion("/projects/calendar").assertSuccess()
        registry.reserveBackup().assertFailure()
        registry.cancelDeletion("/projects/calendar")
        val second = registry.reserveBackup().assertSuccess()
        registry.releaseBackup(first)
        registry.beginDeletion("/projects/calendar").assertFailure()
        registry.releaseBackup(second)
    }

    @Test
    fun cancellingCaptureReleasesSessionsAndProjectChanges() = runTest {
        val registry = registry(testScheduler)
        val location = project("calendar", "/projects/calendar")
        val session = registry.resolve(location).assertSuccess()
        val entered = CompletableDeferred<Unit>()
        val backup = async {
            val reservation = registry.reserveBackup().assertSuccess()
            try {
                entered.complete(Unit)
                awaitCancellation()
            } finally {
                registry.releaseBackup(reservation)
            }
        }
        entered.await()
        try {
            session.send(ChatPrompt("Check calendar", emptyList())).assertFailure()
            registry.resolve(project("notes", "/projects/notes")).assertFailure()
            registry.reserveProjectChange().assertFailure()
        } finally {
            backup.cancel()
            backup.join()
        }
        registry.releaseProjectChange(registry.reserveProjectChange().assertSuccess())
        session.open().assertSuccess()
        registry.reserveBackup().assertFailure()
    }

    @Test
    fun captureRejectsOngoingProjectChangesAndClosingWorkers() = runTest {
        val closing = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val registry = registry(testScheduler) {
            closing.complete(Unit)
            release.await()
            Result.Success(Unit)
        }
        val change = registry.reserveProjectChange().assertSuccess()
        registry.reserveBackup().assertFailure()
        registry.releaseProjectChange(change)
        val location = project("notes", "/projects/notes")
        registry.resolve(location).assertSuccess().open().assertSuccess()
        val unload = async { registry.unloadAll() }
        closing.await()
        try {
            registry.reserveBackup().assertFailure()
        } finally {
            release.complete(Unit)
        }
        unload.await().assertSuccess()
        registry.releaseBackup(registry.reserveBackup().assertSuccess())
    }

    @Test
    fun shutdownWaitsForCaptureToReleaseAnIdleSession() = runTest {
        val registry = registry(testScheduler)
        val location = project("calendar", "/projects/calendar")
        registry.resolve(location).assertSuccess()
        val capture = registry.reserveBackup().assertSuccess()
        val shutdown = async { registry.unloadAll() }
        runCurrent()
        assertFalse(shutdown.isCompleted)
        registry.releaseBackup(capture)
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
        val registry = registry(testScheduler) { Result.Failure("Could not close ${it.value}.") }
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
        closeWorker: suspend (AgentWorkerId) -> Result<Unit, String> = { Result.Success(Unit) },
    ): ProjectSessionRegistry {
        val dispatcher = StandardTestDispatcher(scheduler)
        val device = DeviceTestOwners(dispatcher).deviceControl
        val owners = mutableMapOf<AgentWorkerId, String>()
        val host = mockk<AgentHostGateway> {
            coEvery { open(any(), any(), any(), any(), any()) } coAnswers {
                val worker = AgentWorkerId(firstArg())
                owners[worker] = thirdArg()
                Result.Success(worker)
            }
            every { sendConversation(any(), any()) } returns Result.Success(Unit)
            every { conversationEvents(any()) } returns flow { awaitCancellation() }
            every { close(any()) } just Runs
            coEvery { awaitClosed(any()) } coAnswers {
                val worker = firstArg<AgentWorkerId>()
                val result = closeWorker(worker)
                owners.remove(worker)?.let { device.unregister(it).join() }
                result
            }
        }
        return ProjectSessionRegistry(ConversationSessionFactory(host, device, dispatcher), dispatcher, mockk())
    }
}
