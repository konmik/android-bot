package com.zoffl.mybot.projects

import android.app.Application
import android.content.Context
import com.zoffl.mybot.gateway.projects.ProjectStore
import com.zoffl.mybot.gateway.runtime.AgentStorage
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.stateful.chat.ConversationOrigin
import com.zoffl.mybot.stateful.projects.Project
import com.zoffl.mybot.stateful.projects.cwd
import com.zoffl.mybot.stateful.projects.ProjectChats
import com.zoffl.mybot.stateful.projects.ProjectLock
import com.zoffl.mybot.stateful.projects.ProjectSessionRegistry
import com.zoffl.mybot.stateful.projects.ProjectsState
import com.zoffl.mybot.stateful.projects.SessionLocation
import com.zoffl.mybot.util.Result
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import java.io.File
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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

        assertEquals("Projects are unreadable.", fixture.projects.state.value.error)
        assertEquals("Projects are unreadable.", fixture.projects.selectedLocation().assertFailure())
        assertEquals("Projects are unreadable.", fixture.projects.create("Calendar", "calendar").assertFailure())
        verify(exactly = 0) { fixture.store.save(any()) }
    }

    @Test
    fun newProjectsAreNotPublishedWhenSavingFailsEvenIfCleanupAlsoFails() = runTest {
        val fixture = Fixture(testScheduler)
        val project = Project("Calendar", "calendar")
        every { fixture.store.create("Calendar", "calendar", any()) } returns Result.Success(project)
        every { fixture.store.save(any()) } returnsMany listOf(Result.Failure("Save rejected."), Result.Failure("Save rejected."), Result.Success(Unit))
        every { fixture.store.deleteDirectory(project) } returnsMany listOf(Result.Success(Unit), Result.Failure("Cleanup rejected."))

        assertEquals("Save rejected.", fixture.projects.create("Calendar", "calendar").assertFailure())
        assertEquals("Save rejected. Cleanup rejected.", fixture.projects.create("Calendar", "calendar").assertFailure())
        assertEquals(emptyList<Project>(), fixture.projects.state.value.projects.projects)
        verify(exactly = 2) { fixture.store.deleteDirectory(project) }
        assertEquals(project, fixture.projects.create("Calendar", "calendar").assertSuccess())
        assertEquals(listOf(project), fixture.projects.state.value.projects.projects)
    }

    @Test
    fun directoryAliasesReuseTheSavedProjectSessionAfterTwoFailedAssignments() = runTest {
        val project = Project("Calendar", "calendar")
        val sibling = Project("Notes", "notes", "notes-session")
        val fixture = Fixture(testScheduler, Result.Success(ProjectsState(listOf(project, sibling))))
        every { fixture.store.directory(match { it.folder == project.folder }) } returnsMany
            listOf(Result.Failure("Folder is unavailable."), Result.Success(files.root), Result.Success(files.root), Result.Success(files.root))
        every { fixture.store.save(any()) } returnsMany listOf(Result.Failure("Save rejected."), Result.Success(Unit))

        assertEquals("Folder is unavailable.", fixture.projects.forDirectory("/projects/calendar/").assertFailure())
        assertEquals("Save rejected.", fixture.projects.forDirectory("/projects/calendar").assertFailure())
        assertNull(fixture.projects.project(project.folder).assertSuccess().sessionId)
        val location = fixture.projects.forDirectory("/projects//calendar").assertSuccess()
        assertEquals("/projects/calendar", location.cwd)
        assertEquals(ConversationOrigin.Bot, location.origin)
        assertEquals(location.id, fixture.projects.project(project.folder).assertSuccess().sessionId)
        assertEquals(location, fixture.projects.forDirectory("/projects/calendar/").assertSuccess())
        assertEquals(sibling, fixture.projects.project(sibling.folder).assertSuccess())
        verify(exactly = 2) { fixture.store.save(any()) }
    }

    @Test
    fun missingSelectionAndInvalidPathsDoNotCreateSessionIdentities() = runTest {
        val fixture = Fixture(testScheduler, Result.Success(ProjectsState(selectedFolder = "deleted")))

        assertEquals("Unknown project.", fixture.projects.selectedLocation().assertFailure())
        for (path in listOf("workspace", "/projects\\calendar", "/projects/./calendar", "/projects/calendar/..")) {
            assertEquals("Invalid conversation folder.", fixture.projects.forDirectory(path).assertFailure())
        }
        assertEquals(SessionLocation("workspace-session", "/workspace", ConversationOrigin.OpenChat),
            fixture.projects.forDirectory("//workspace/").assertSuccess())
        verify(exactly = 0) { fixture.store.save(any()) }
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
        loaded: Result<ProjectsState, String> = Result.Success(ProjectsState()),
        root: File = files.newFolder(),
        realFolderSessions: Boolean = false,
    ) {
        private val context = mockk<Context> { every { filesDir } returns root }
        private val storage = AgentStorage(context)
        val store: ProjectStore = if (realFolderSessions) {
            spyk(ProjectStore(context, storage)) {
                every { load() } returns loaded
                every { ensureChatSessionId() } returns Result.Success("workspace-session")
            }
        } else {
            mockk {
                every { load() } returns loaded
                every { ensureChatSessionId() } returns Result.Success("workspace-session")
            }
        }
        private val dispatcher = StandardTestDispatcher(scheduler)
        private val lock = ProjectLock()
        private val registry = ProjectSessionRegistry(mockk(), mockk(), store, dispatcher, lock)
        val projects = ProjectChats(store, lock, registry, dispatcher)
    }
}
