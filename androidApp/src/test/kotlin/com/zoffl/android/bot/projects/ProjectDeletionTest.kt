package com.zoffl.android.bot.projects

import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.projects.ProjectStore
import com.zoffl.android.bot.gateway.projects.StoredProject
import com.zoffl.android.bot.gateway.projects.StoredProjectsSnapshot
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.projects.Project
import com.zoffl.android.bot.stateful.projects.ProjectChats
import com.zoffl.android.bot.stateful.projects.ProjectLock
import com.zoffl.android.bot.stateful.projects.ProjectSession
import com.zoffl.android.bot.stateful.projects.ProjectSessionRegistry
import com.zoffl.android.bot.stateful.projects.ProjectSessionRegistryState
import com.zoffl.android.bot.stateful.schedule.ScheduleTasks
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.writeLog
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProjectDeletionTest {
    private class Fixture(
        scheduler: TestCoroutineScheduler,
        selectedFolder: String? = null,
    ) {
        val dispatcher = StandardTestDispatcher(scheduler)
        val stored = StoredProjectsSnapshot(
            projects = listOf(StoredProject("Alpha", "alpha")),
            selectedFolder = selectedFolder,
        )
        val store = mockk<ProjectStore> {
            coEvery { load() } returns Result.Success(stored)
            coEvery { ensureSessionIdForCwd("/workspace") } returns Result.Success("workspace-session")
            coEvery { ensureSessionIdForCwd("/workspace") } returns Result.Success("workspace-session")
            coEvery { checkProjectDirectory("alpha") } returns Result.Success(Unit)
            coEvery { checkFolderSessionsWithin("/projects/alpha") } returns Result.Success(Unit)
            coEvery { deleteDirectory("alpha") } returns Result.Success(Unit)
            coEvery { removeFolderSessionIds("/projects/alpha") } returns Result.Success(Unit)
            coEvery { save(any()) } returns Result.Success(Unit)
        }
        val restoredSession = mockk<ProjectSession> {
            coEvery { open() } returns Result.Success(Unit)
        }
        val registry = mockk<ProjectSessionRegistry> {
            every { state } returns MutableStateFlow(ProjectSessionRegistryState())
            every { rejectedPrompts } returns emptyFlow()
            coEvery { beginDeletion("/projects/alpha") } returns Result.Success(Unit)
            coEvery { closeDirectory("/projects/alpha") } returns Result.Success(Unit)
            coEvery { finishDeletion("/projects/alpha") } returns Result.Success(Unit)
            coEvery { cancelDeletion("/projects/alpha") } just Runs
            coEvery { activate() } returns Result.Success(Unit)
            coEvery { resolve(any()) } returns Result.Success(restoredSession)
        }
        val schedules = mockk<ScheduleTasks> {
            coEvery { deleteForDirectory("/projects/alpha") } returns Result.Success(Unit)
        }
        val projects = ProjectChats(store, ProjectLock(mockDispatchers()), registry, schedules, mockDispatchers(dispatcher))
    }

    @Test
    fun deletesSchedulesClosesRemovesFinishesAndRestoresSelectedWhenSelected() = runTest {
        val fixture = Fixture(testScheduler, selectedFolder = "alpha")

        fixture.projects.delete("alpha").assertSuccess()

        coVerifyOrder {
            fixture.registry.beginDeletion("/projects/alpha")
            fixture.schedules.deleteForDirectory("/projects/alpha")
            fixture.registry.closeDirectory("/projects/alpha")
            fixture.store.deleteDirectory("alpha")
            fixture.store.removeFolderSessionIds("/projects/alpha")
            fixture.store.save(StoredProjectsSnapshot(emptyList(), null))
            fixture.registry.finishDeletion("/projects/alpha")
            fixture.registry.activate()
            fixture.restoredSession.open()
        }
        coVerify(exactly = 0) { fixture.registry.cancelDeletion(any()) }
        assertEquals(emptyList<Project>(), fixture.projects.state.value.projects.projects)
    }

    @Test
    fun unknownProjectFailsBeforeDeletingSchedulesOrCancelling() = runTest {
        val fixture = Fixture(testScheduler)

        assertEquals("Unknown project.", fixture.projects.delete("missing").assertFailure())

        coVerify(exactly = 0) { fixture.registry.beginDeletion(any()) }
        coVerify(exactly = 0) { fixture.schedules.deleteForDirectory(any()) }
        coVerify(exactly = 0) { fixture.registry.cancelDeletion(any()) }
    }

    @Test
    fun scheduleDeletionFailureRollsBackDeletionReservation() = runTest {
        val fixture = Fixture(testScheduler)
        coEvery { fixture.schedules.deleteForDirectory("/projects/alpha") } returns Result.Failure("Schedule error.")

        assertEquals("Schedule error.", fixture.projects.delete("alpha").assertFailure())

        coVerify(exactly = 0) { fixture.registry.closeDirectory(any()) }
        coVerify(exactly = 0) { fixture.store.deleteDirectory(any()) }
        coVerify(exactly = 1) { fixture.registry.cancelDeletion("/projects/alpha") }
    }

    @Test
    fun completeDeleteFailureRollsBackDeletionReservation() = runTest {
        val fixture = Fixture(testScheduler)
        coEvery { fixture.store.deleteDirectory("alpha") } returns Result.Failure("Delete failed.")

        assertEquals("Delete failed.", fixture.projects.delete("alpha").assertFailure())

        coVerify(exactly = 0) { fixture.registry.finishDeletion(any()) }
        coVerify(exactly = 1) { fixture.registry.cancelDeletion("/projects/alpha") }
    }

    @Test
    fun callerCancellationStillRunsOwnerScopedDeletionToCompletion() = runTest {
        val fixture = Fixture(testScheduler, selectedFolder = "alpha")
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        var cancelled = false
        coEvery { fixture.schedules.deleteForDirectory("/projects/alpha") } coAnswers {
            entered.complete(Unit)
            gate.await()
            Result.Success(Unit)
        }

        val caller = launch(fixture.dispatcher) {
            try {
                fixture.projects.delete("alpha")
            } catch (error: CancellationException) {
                cancelled = true
                throw error
            }
        }
        entered.await()
        caller.cancelAndJoin()
        assertTrue(cancelled)

        gate.complete(Unit)
        advanceUntilIdle()

        coVerifyOrder {
            fixture.registry.beginDeletion("/projects/alpha")
            fixture.schedules.deleteForDirectory("/projects/alpha")
            fixture.registry.closeDirectory("/projects/alpha")
            fixture.store.deleteDirectory("alpha")
            fixture.registry.finishDeletion("/projects/alpha")
            fixture.registry.activate()
            fixture.restoredSession.open()
        }
        coVerify(exactly = 0) { fixture.registry.cancelDeletion(any()) }
        assertEquals(emptyList<Project>(), fixture.projects.state.value.projects.projects)
    }

    @Test
    fun cancelDeletionErrorDoesNotHideOriginalFailure() = runTest {
        mockkStatic("com.zoffl.android.bot.util.LogKt")
        try {
            every { writeLog(any(), any(), any()) } just Runs
            val fixture = Fixture(testScheduler)
            coEvery { fixture.schedules.deleteForDirectory("/projects/alpha") } returns Result.Failure("Schedule error.")
            coEvery { fixture.registry.cancelDeletion("/projects/alpha") } throws IllegalStateException("Restore failed")

            assertEquals("Schedule error.", fixture.projects.delete("alpha").assertFailure())
        } finally {
            unmockkStatic("com.zoffl.android.bot.util.LogKt")
        }
    }
}
