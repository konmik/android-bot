package com.zoffl.mybot.projects

import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.gateway.runtime.AgentStorage
import android.content.Context
import android.content.ContextWrapper
import android.system.Os
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import com.zoffl.mybot.gateway.projects.ProjectStore
import com.zoffl.mybot.stateful.projects.Project
import com.zoffl.mybot.stateful.projects.ProjectsState
import com.zoffl.mybot.stateful.projects.selected

class ProjectValidationTest {
    private val base = InstrumentationRegistry.getInstrumentation().targetContext
    private val preferences = "project-validation-${UUID.randomUUID()}"

    @get:Rule
    val temporary = TemporaryFolder(base.cacheDir)

    private val context = spyk(ContextWrapper(base)).apply {
            every { filesDir } answers { temporary.root }
            every { getSharedPreferences(any(), any()) } answers { val name = arg<String>(0); val mode = arg<Int>(1); base.getSharedPreferences("$preferences-$name", mode) }
        }

    @After
    fun removePreferences() {
        context.getSharedPreferences("linux-projects", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun aProjectWithoutASavedConversationDoesNotReuseAnotherProjectsSession() {
        ProjectStore(context, storage = AgentStorage(context)).save(ProjectsState(listOf(
            Project("First", "first", " "), Project("Second", "second", "second-session"),
        ), "first")).assertSuccess()

        val restored = ProjectStore(context, storage = AgentStorage(context)).load().assertSuccess()

        assertEquals("first", restored.selectedFolder)
        assertEquals(null, restored.selected?.sessionId)
        assertEquals("second-session", restored.projects.single { it.folder == "second" }.sessionId)
    }

    @Test
    fun changingTheSelectedProjectSurvivesReloadWithoutChangingItsFilesOrConversations() {
        val store = ProjectStore(context, storage = AgentStorage(context))
        val first = store.create("First", "first", ProjectsState()).assertSuccess().copy(sessionId = "first-session")
        val second = store.create("Second", "second", ProjectsState(listOf(first))).assertSuccess().copy(sessionId = "second-session")
        val note = File(store.directory(first).assertSuccess(), "notes.txt").apply { writeText("Keep my notes") }
        store.save(ProjectsState(listOf(first, second), first.folder)).assertSuccess()

        store.save(ProjectsState(listOf(first, second), second.folder)).assertSuccess()
        val restored = ProjectStore(context, storage = AgentStorage(context)).load().assertSuccess()

        assertEquals("Second", restored.selected?.name)
        assertEquals("second-session", restored.selected?.sessionId)
        assertEquals("first-session", restored.projects.single { it.folder == first.folder }.sessionId)
        assertEquals("Keep my notes", note.readText())
    }

    @Test
    fun invalidProjectNamesAndFoldersDoNotCreateFiles() {
        val store = ProjectStore(context, storage = AgentStorage(context))
        for ((name, folder) in listOf(" " to "folder", "Name" to "bad\u0000folder", "Name" to "../outside", "Name" to "a/b")) {
            store.create(name, folder, ProjectsState()).assertFailure()

            assertFalse(File(temporary.root, "linux/data/projects").exists())
        }
        assertEquals(emptyList<Project>(), store.load().assertSuccess().projects)
    }

    @Test
    fun creatingAProjectNeverOverwritesAnExistingFolder() {
        val note = File(temporary.root, "linux/data/projects/existing/notes.txt").apply { parentFile!!.mkdirs(); writeText("Keep my notes") }

        ProjectStore(context, storage = AgentStorage(context)).create("Name", "existing", ProjectsState()).assertFailure()

        assertEquals("Keep my notes", note.readText())
        assertEquals(emptyList<Project>(), ProjectStore(context, storage = AgentStorage(context)).load().assertSuccess().projects)
    }

    @Test
    fun retryingProjectDeletionDoesNotRemoveOtherProjectsFiles() {
        val store = ProjectStore(context, storage = AgentStorage(context))
        val first = store.create("First", "first", ProjectsState()).assertSuccess()
        val second = store.create("Second", "second", ProjectsState(listOf(first))).assertSuccess()
        File(store.directory(first).assertSuccess(), "nested/notes.txt").apply { parentFile!!.mkdirs(); writeText("Delete this") }
        val retained = File(store.directory(second).assertSuccess(), "notes.txt").apply { writeText("Keep this") }

        store.deleteDirectory(first).assertSuccess()
        store.deleteDirectory(first).assertSuccess()

        assertFalse(File(temporary.root, "linux/data/projects/first").exists())
        assertEquals("Keep this", retained.readText())
    }

    @Test
    fun openingAProjectNeverReplacesAFileWithADirectory() {
        val blocked = File(temporary.root, "linux/data/projects/blocked").apply { parentFile!!.mkdirs(); writeText("Keep this file") }

        ProjectStore(context, storage = AgentStorage(context)).directory(Project("Project", "blocked")).assertFailure()

        assertEquals("Keep this file", blocked.readText())
    }

    @Test
    fun aLinkedProjectsRootCannotCreateFilesOutsideProjectAgentStorage() {
        val outside = temporary.newFolder("outside")
        val note = File(outside, "notes.txt").apply { writeText("Keep this") }
        val link = File(temporary.root, "linux/data/projects")
        check(link.parentFile!!.mkdirs())
        Os.symlink(outside.path, link.path)
        try {
            ProjectStore(context, storage = AgentStorage(context)).create("Name", "new", ProjectsState()).assertFailure()

            assertEquals("Keep this", note.readText())
            assertFalse(File(outside, "new").exists())
        } finally {
            link.delete()
        }
    }
}
