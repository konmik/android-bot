package com.zoffl.android.bot.projects

import com.zoffl.android.bot.fixtures.mockDispatchers
import android.app.Application
import android.content.Context
import com.zoffl.android.bot.gateway.projects.ProjectStore
import com.zoffl.android.bot.gateway.projects.StoredProject
import com.zoffl.android.bot.gateway.projects.StoredProjectsSnapshot
import com.zoffl.android.bot.gateway.runtime.AgentStorage
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.chat.ConversationOrigin
import com.zoffl.android.bot.stateful.projects.Project
import com.zoffl.android.bot.stateful.projects.ProjectChats
import com.zoffl.android.bot.stateful.projects.ProjectLock
import com.zoffl.android.bot.stateful.AppVisibility
import com.zoffl.android.bot.stateful.projects.ProjectSessionRegistry
import com.zoffl.android.bot.stateful.projects.SessionLocation
import com.zoffl.android.bot.util.Result
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import java.io.File
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ProjectRepositoryTest {
    @get:Rule val files = TemporaryFolder()

    @Test
    fun failedProjectLoadCannotBeMistakenForAnEmptyRepository() = runTest {
        val fixture = Fixture(testScheduler, loaded = Result.Failure("Projects are unreadable."))

        assertEquals("Projects are unreadable.", fixture.projects.initialize().assertFailure())
        assertEquals("Projects are unreadable.", fixture.projects.state.value.error)
        assertEquals("Projects are unreadable.", fixture.projects.selectedLocation().assertFailure())
        assertEquals("Projects are unreadable.", fixture.projects.create("Calendar", "calendar").assertFailure())
        coVerify(exactly = 0) { fixture.store.save(any()) }
    }

    @Test
    fun newProjectsAreNotPublishedWhenSavingFailsEvenIfCleanupAlsoFails() = runTest {
        val fixture = Fixture(testScheduler)
        val project = Project("Calendar", "calendar")
        coEvery { fixture.store.create("Calendar", "calendar", any()) } returns Result.Success(StoredProject("Calendar", "calendar"))
        coEvery { fixture.store.save(any()) } returnsMany listOf(Result.Failure("Save rejected."), Result.Failure("Save rejected."), Result.Success(Unit))
        coEvery { fixture.store.deleteDirectory(project.folder) } returnsMany listOf(Result.Success(Unit), Result.Failure("Cleanup rejected."))

        assertEquals("Save rejected.", fixture.projects.create("Calendar", "calendar").assertFailure())
        assertEquals("Save rejected. Cleanup rejected.", fixture.projects.create("Calendar", "calendar").assertFailure())
        assertEquals(emptyList<Project>(), fixture.projects.state.value.projects.projects)
        coVerify(exactly = 2) { fixture.store.deleteDirectory(project.folder) }
        assertEquals(project, fixture.projects.create("Calendar", "calendar").assertSuccess())
        assertEquals(listOf(project), fixture.projects.state.value.projects.projects)
    }

    @Test
    fun directoryAliasesReuseTheSavedProjectSessionAfterTwoFailedAssignments() = runTest {
        val project = Project("Calendar", "calendar")
        val sibling = Project("Notes", "notes")
        val fixture = Fixture(testScheduler, Result.Success(StoredProjectsSnapshot(listOf(
            StoredProject("Calendar", "calendar"),
            StoredProject("Notes", "notes", "notes-session"),
        ))))
        coEvery { fixture.store.ensureProjectDirectory(project.folder) } returnsMany
            listOf(Result.Failure("Folder is unavailable."), Result.Success(Unit), Result.Success(Unit), Result.Success(Unit))
        coEvery { fixture.store.ensureSessionIdForCwd("/projects/calendar") } returnsMany
            listOf(Result.Failure("Save rejected."), Result.Success("calendar-session"), Result.Success("calendar-session"))

        assertEquals("Folder is unavailable.", fixture.projects.forDirectory("/projects/calendar/").assertFailure())
        assertEquals("Save rejected.", fixture.projects.forDirectory("/projects/calendar").assertFailure())
        val location = fixture.projects.forDirectory("/projects//calendar").assertSuccess()
        assertEquals("/projects/calendar", location.cwd)
        assertEquals(ConversationOrigin.Bot, location.origin)
        assertEquals("calendar-session", location.id)
        assertEquals(location, fixture.projects.forDirectory("/projects/calendar/").assertSuccess())
        assertEquals(sibling, fixture.projects.project(sibling.folder).assertSuccess())
        coVerify(exactly = 3) { fixture.store.ensureSessionIdForCwd("/projects/calendar") }
    }

    @Test
    fun missingSelectionAndInvalidPathsDoNotCreateSessionIdentities() = runTest {
        val fixture = Fixture(testScheduler, Result.Success(StoredProjectsSnapshot(selectedFolder = "deleted")))

        assertEquals("Unknown project.", fixture.projects.selectedLocation().assertFailure())
        for (path in listOf("workspace", "/projects\\calendar", "/projects/./calendar", "/projects/calendar/..")) {
            assertEquals("Invalid conversation folder.", fixture.projects.forDirectory(path).assertFailure())
        }
        assertEquals(SessionLocation("workspace-session", "/workspace", ConversationOrigin.OpenChat),
            fixture.projects.forDirectory("//workspace/").assertSuccess())
        coVerify(exactly = 0) { fixture.store.save(any()) }
    }

    @Test
    fun corruptFolderIndexBlocksUnregisteredSessionsWithoutChangingTheIndex() = runTest {
        val root = files.newFolder()
        val index = File(root, "linux/data/sessions/folders.json").apply {
            parentFile!!.mkdirs()
            writeText("corrupt")
        }
        val fixture = Fixture(testScheduler, root = root, realFolderSessions = true)

        fixture.projects.forDirectory("/tmp/report").assertFailure()
        assertEquals("corrupt", index.readText())
        assertEquals("workspace-session", fixture.projects.forDirectory("/workspace").assertSuccess().id)
    }

    private inner class Fixture(
        scheduler: TestCoroutineScheduler,
        loaded: Result<StoredProjectsSnapshot, String> = Result.Success(StoredProjectsSnapshot()),
        root: File = files.newFolder(),
        realFolderSessions: Boolean = false,
    ) {
        private val dispatcher = StandardTestDispatcher(scheduler)
        private val context = mockk<Context> { every { filesDir } returns root }
        private val storage = AgentStorage(context, mockDispatchers(dispatcher))
        val store: ProjectStore = if (realFolderSessions) {
            spyk(ProjectStore(context, storage, mockDispatchers(dispatcher))) {
                coEvery { load() } returns loaded
                coEvery { ensureSessionIdForCwd("/workspace") } returns Result.Success("workspace-session")
                coEvery { ensureSessionIdForCwd("/workspace") } returns Result.Success("workspace-session")
            }
        } else {
            mockk {
                coEvery { load() } returns loaded
                coEvery { ensureSessionIdForCwd("/workspace") } returns Result.Success("workspace-session")
                coEvery { ensureSessionIdForCwd("/workspace") } returns Result.Success("workspace-session")
            }
        }
        private val lock = ProjectLock(mockDispatchers())
        private val registry = ProjectSessionRegistry(mockk(), mockk(), store, mockDispatchers(dispatcher), lock, AppVisibility(mockDispatchers(dispatcher)))
        val projects = ProjectChats(store, lock, registry, mockk(), mockDispatchers(dispatcher))
    }
}
