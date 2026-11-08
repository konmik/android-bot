package com.zoffl.mybot.projects

import io.mockk.every

import kotlinx.serialization.json.jsonObject

import kotlinx.serialization.json.JsonObject

import kotlinx.coroutines.flow.flow

import com.zoffl.mybot.util.appJson

import com.zoffl.mybot.util.captureResult

import com.zoffl.mybot.fixtures.conversationSession

import android.content.Context

import com.zoffl.mybot.stateful.projects.SessionLocation
import com.zoffl.mybot.stateful.projects.ConversationSessionFactory
import com.zoffl.mybot.gateway.runtime.AgentWorkerId
import io.mockk.*
import com.zoffl.mybot.stateful.projects.StoredProjectRepository
import android.app.Application
import com.zoffl.mybot.DeviceTestOwners
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ConversationSession
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.gateway.runtime.AgentHostGateway
import com.zoffl.mybot.gateway.runtime.AgentStorage
import com.zoffl.mybot.gateway.runtime.ChatIdentityStore
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.assertFailsWith
import com.zoffl.mybot.gateway.projects.ProjectStore
import com.zoffl.mybot.stateful.projects.Project
import com.zoffl.mybot.stateful.projects.ProjectSessionRegistry
import com.zoffl.mybot.stateful.projects.ProjectChats

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ProjectSessionRegistryFailureTest {
    @Test
    fun unreadableProjectRecordsDoNotOpenAConversationOrHideTheirFailure() = runTest {
        val fixture = Fixture(testScheduler, unreadableProjects = true)
        val sessions = fixture.sessions()
        try {
            runCurrent()
            assertTrue(sessions.providerContext().assertFailure().isNotBlank())
            assertEquals(ChatPhase.Failed, sessions.state.value.chat.phase)
            assertTrue(sessions.state.value.projects.error?.isNotBlank() == true)
            assertEquals(0, fixture.opened)
        } finally { sessions.close() }
    }

    @Test
    fun closingBeforeInitializationRejectsWorkWithoutStartingResources() = runTest {
        val fixture = Fixture(testScheduler)
        val sessions = fixture.sessions()
        sessions.close()
        sessions.close()
        runCurrent()
        assertEquals("The project session is unavailable.", sessions.providerContext().assertFailure())
        assertEquals("The session is closed.", sessions.select(null).assertFailure())
        var backupStarted = false
        sessions.whenQuiescent { backupStarted = true; Result.Success(Unit) }.assertFailure()
        assertFalse(backupStarted)
        assertFalse(sessions.send("After close"))
        sessions.loadOlder()
        runCurrent()
        assertEquals(0, fixture.opened)
    }

    @Test
    fun aFailedDeletionKeepsTheFolderAndReleasesItsSchedulingBlock() = runTest {
        val fixture = Fixture(testScheduler)
        val project = fixture.project("Calendar", "calendar")
        fixture.repository.select(project.id).assertSuccess()
        val marker = fixture.marker(project)
        val sessions = fixture.sessions()
        try {
            runCurrent()
            val id = checkNotNull(sessions.providerContext().assertSuccess().sessionId)
            var recordsRemoved = false
            assertEquals("Could not cancel scheduled work.", sessions.removeDirectory("/projects/calendar", setOf(id),
                beforeRemove = mockk<suspend () -> Result<Unit, String>> {
                    coEvery { this@mockk.invoke() } coAnswers { Result.Failure("Could not cancel scheduled work.") }
                },
                removeRecords = mockk<() -> Result<Unit, String>> {
                    every { this@mockk.invoke() } answers { recordsRemoved = true; fixture.repository.remove(project) }
                }).assertFailure())
            assertFalse(recordsRemoved)
            assertTrue(marker.isFile)
            assertEquals(project.id, fixture.repository.state.value.selectedId)
            sessions.withScheduledTurn("/projects/calendar") { Result.Success(Unit) }.assertSuccess()
            assertEquals(id, sessions.providerContext().assertSuccess().sessionId)
            assertEquals(0, fixture.opened)
        } finally { sessions.close() }
    }

    @Test
    fun failedRecordRemovalKeepsTheSelectedFolderAvailableForRetry() = runTest {
        val fixture = Fixture(testScheduler)
        val project = fixture.project("Calendar", "calendar")
        fixture.repository.select(project.id).assertSuccess()
        val marker = fixture.marker(project)
        val sessions = fixture.sessions()
        try {
            runCurrent()
            val context = sessions.providerContext().assertSuccess()
            assertEquals("Storage is unavailable.", sessions.removeDirectory(context.cwd, setOf(checkNotNull(context.sessionId)),
                beforeRemove = mockk<suspend () -> Result<Unit, String>> {
                    coEvery { this@mockk.invoke() } coAnswers { Result.Success(Unit) }
                },
                removeRecords = mockk<() -> Result<Unit, String>> {
                    every { this@mockk.invoke() } answers { Result.Failure("Storage is unavailable.") }
                }).assertFailure())
            assertTrue(marker.isFile)
            assertEquals(context, sessions.providerContext().assertSuccess())
            sessions.withScheduledTurn(context.cwd) { Result.Success(Unit) }.assertSuccess()
            sessions.removeDirectory(context.cwd, setOf(checkNotNull(context.sessionId)),
                beforeRemove = mockk<suspend () -> Result<Unit, String>> {
                    coEvery { this@mockk.invoke() } coAnswers { Result.Success(Unit) }
                },
                removeRecords = mockk<() -> Result<Unit, String>> {
                    every { this@mockk.invoke() } answers { fixture.repository.remove(project) }
                }).assertSuccess()
            assertFalse(marker.exists())
        } finally { sessions.close() }
    }

    @Test
    fun folderDeletionWaitsForClosingRuntimeAndRejectsNewWorkUntilItFinishes() = runTest {
        val fixture = Fixture(testScheduler)
        val project = fixture.project("Calendar", "calendar")
        fixture.repository.select(project.id).assertSuccess()
        val marker = fixture.marker(project)
        val sessions = fixture.sessions()
        val closed = CompletableDeferred<Unit>()
        try {
            runCurrent()
            val context = sessions.providerContext().assertSuccess()
            coEvery { fixture.reservations.protectStorage(any()) } coAnswers {
                closed.await()
                Result.Success("storage")
            }
            var recordsRemoved = false
            val removing = backgroundScope.async {
                sessions.removeDirectory(context.cwd, setOf(checkNotNull(context.sessionId)),
                    beforeRemove = mockk<suspend () -> Result<Unit, String>> {
                    coEvery { this@mockk.invoke() } coAnswers { Result.Success(Unit) }
                },
                    removeRecords = mockk<() -> Result<Unit, String>> {
                    every { this@mockk.invoke() } answers { recordsRemoved = true; fixture.repository.remove(project) }
                })
            }
            runCurrent()
            assertFalse(removing.isCompleted)
            assertFalse(recordsRemoved)
            assertTrue(marker.isFile)
            assertFalse(sessions.send("Do not recreate this folder"))
            sessions.loadOlder()
            assertEquals("The folder is being deleted.", sessions.withScheduledTurn(context.cwd) { Result.Success(Unit) }.assertFailure())
            closed.complete(Unit)
            removing.await().assertSuccess()
            assertTrue(recordsRemoved)
            assertFalse(marker.exists())
            assertEquals("/workspace", sessions.providerContext().assertSuccess().cwd)
        } finally { closed.complete(Unit); sessions.close() }
    }

    @Test
    fun deletingTheSelectedProjectPreservesOtherFoldersAndReturnsToTheDefaultChat() = runTest {
        val fixture = Fixture(testScheduler)
        val selected = fixture.project("Calendar", "calendar")
        val other = fixture.project("Notes", "notes")
        val removed = fixture.marker(selected)
        val retained = fixture.marker(other)
        fixture.repository.select(selected.id).assertSuccess()
        val sessions = fixture.sessions()
        try {
            runCurrent()
            val context = sessions.providerContext().assertSuccess()
            sessions.removeDirectory(context.cwd, setOf(checkNotNull(context.sessionId)),
                beforeRemove = mockk<suspend () -> Result<Unit, String>> {
                    coEvery { this@mockk.invoke() } coAnswers { Result.Success(Unit) }
                },
                removeRecords = mockk<() -> Result<Unit, String>> {
                    every { this@mockk.invoke() } answers { fixture.repository.remove(selected) }
                }).assertSuccess()
            runCurrent()
            assertFalse(removed.exists())
            assertTrue(retained.isFile)
            assertEquals(listOf(other.id), sessions.state.value.projects.projects.map { it.id })
            assertEquals(null, sessions.state.value.projects.selectedId)
            val fallback = sessions.providerContext().assertSuccess()
            assertEquals("/workspace", fallback.cwd)
            assertEquals(fixture.repository.state.value.chatSessionId.assertSuccess(), fallback.sessionId)
        } finally { sessions.close() }
    }

    @Test
    fun backupsExcludeChatWorkAndReleaseTheChatAfterBothFailuresAndExceptions() = runTest {
        val fixture = Fixture(testScheduler)
        val sessions = fixture.sessions()
        try {
            runCurrent()
            val context = sessions.providerContext().assertSuccess()
            assertEquals("Upload failed.", sessions.whenQuiescent {
                assertFalse(sessions.send("During backup"))
                sessions.loadOlder()
                assertEquals(0, fixture.opened)
                Result.Failure("Upload failed.")
            }.assertFailure())
            assertFailsWith<IllegalStateException> {
                sessions.whenQuiescent<Unit> { throw IllegalStateException("Archive failed") }
            }
            assertEquals("Saved", sessions.whenQuiescent { Result.Success("Saved") }.assertSuccess())
            assertEquals(context, sessions.providerContext().assertSuccess())
            assertTrue(sessions.send("After backup"))
            runCurrent()
            assertEquals("After backup", sessions.state.value.chat.rejectedPrompt?.text)
        } finally { sessions.close() }
    }

    @Test
    fun projectChangesAndClosingRuntimeReservationsPreventBackupUntilTheyFinish() = runTest {
        val fixture = Fixture(testScheduler)
        val sessions = fixture.sessions()
        val release = CompletableDeferred<Unit>()
        val runtimeClosed = CompletableDeferred<Unit>()
        try {
            runCurrent()
            val changing = backgroundScope.async {
                sessions.changeProjects { release.await(); Result.Success(Unit) }
            }
            runCurrent()
            var backupStarted = false
            sessions.whenQuiescent { backupStarted = true; Result.Success(Unit) }.assertFailure()
            assertFalse(backupStarted)
            release.complete(Unit)
            changing.await().assertSuccess()
            every { fixture.reservations.prepareBackup() } returns Result.Failure("Actions are running. Wait until they finish before backing up.")
            sessions.whenQuiescent { backupStarted = true; Result.Success(Unit) }.assertFailure()
            assertFalse(backupStarted)
            every { fixture.reservations.prepareBackup() } returns Result.Success(Unit)
            runtimeClosed.complete(Unit)
            sessions.whenQuiescent { backupStarted = true; Result.Success(Unit) }.assertSuccess()
            assertTrue(backupStarted)
        } finally { release.complete(Unit); runtimeClosed.complete(Unit); sessions.close() }
    }

    @Test
    fun cancellingABackupReleasesItsLockAndAllowsChatWorkAgain() = runTest {
        val fixture = Fixture(testScheduler)
        val sessions = fixture.sessions()
        try {
            runCurrent()
            val entered = CompletableDeferred<Unit>()
            val backup = backgroundScope.async {
                sessions.whenQuiescent<Unit> { entered.complete(Unit); awaitCancellation() }
            }
            runCurrent()
            assertTrue(entered.isCompleted)
            assertFalse(sessions.send("During backup"))
            backup.cancelAndJoin()
            sessions.whenQuiescent { Result.Success(Unit) }.assertSuccess()
            assertTrue(sessions.send("After cancellation"))
        } finally { sessions.close() }
    }

    private class Fixture(scheduler: TestCoroutineScheduler, unreadableProjects: Boolean = false) {
        private val app = RuntimeEnvironment.getApplication()
        private val storage = AgentStorage(app)
        private val store: ProjectStore
        val repository: StoredProjectRepository
        val reservations = mockk<AgentHostGateway> { coEvery { protectStorage(any()) } returns Result.Success("storage"); every { releaseStorage(any()) } returns Unit; every { prepareBackup() } returns Result.Success(Unit) }
        private val dispatcher = StandardTestDispatcher(scheduler)
        private val deviceControl = DeviceTestOwners(dispatcher).deviceControl
        var opened = 0
            private set

        init {
            if (unreadableProjects) app.getSharedPreferences("linux-projects", 0).edit().putString("items", "invalid").commit()
            store = ProjectStore(app, storage)
            repository = StoredProjectRepository(store, ChatIdentityStore(app), storage)
        }

        fun project(name: String, folder: String): Project = repository.create(name, folder).assertSuccess()
        fun marker(project: Project): File = File(store.directory(project).assertSuccess(), "preserved.txt").apply { writeText(project.name) }

        fun sessions() =
            ProjectChats(repository = repository, host = reservations, registry = ProjectSessionRegistry(createSession = mockk<ConversationSessionFactory> { every { this@mockk.invoke(any()) } answers {
                val location = firstArg<SessionLocation>()
                opened++
                    conversationSession(origin = location.origin, savedId = location.id, directory = location.directory, cwd = location.cwd, deviceControl = deviceControl,
            ioDispatcher = dispatcher,
            host = mockk<AgentHostGateway> {
            coEvery { open(any(), any(), any(), any(), any()) } coAnswers {
                Result.Failure("Offline runtime")

            }
        })
            } }, dispatcher = dispatcher),  dispatcher = dispatcher)
    }
}
