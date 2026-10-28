package com.zoffl.mybot.projects

import com.zoffl.mybot.runtime.AgentStorage
import android.content.Context
import android.content.ContextWrapper
import android.system.Os
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProjectValidationTest {
    private val base = InstrumentationRegistry.getInstrumentation().targetContext
    private val preferences = "project-validation-${UUID.randomUUID()}"

    @get:Rule
    val temporary = TemporaryFolder(base.cacheDir)

    private val context = object : ContextWrapper(base) {
        override fun getFilesDir() = temporary.root
        override fun getSharedPreferences(name: String, mode: Int) = base.getSharedPreferences("$preferences-$name", mode)
    }

    @After
    fun removePreferences() {
        context.getSharedPreferences("projects", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun aProjectWithoutASavedConversationDoesNotReuseAnotherProjectsSession() {
        ProjectStore(context, storage = AgentStorage(context.filesDir)).save(ProjectsState(listOf(
            Project("first", "First", "first", " "), Project("second", "Second", "second", "second-session"),
        ), "first"))

        val restored = ProjectStore(context, storage = AgentStorage(context.filesDir)).load()

        assertEquals("first", restored.selectedId)
        assertEquals(null, restored.selected?.sessionId)
        assertEquals("second-session", restored.projects.single { it.id == "second" }.sessionId)
    }

    @Test
    fun changingTheSelectedProjectSurvivesReloadWithoutChangingItsFilesOrConversations() {
        val store = ProjectStore(context, storage = AgentStorage(context.filesDir))
        val first = store.create("First", "first", ProjectsState()).copy(sessionId = "first-session")
        val second = store.create("Second", "second", ProjectsState(listOf(first))).copy(sessionId = "second-session")
        val note = File(store.directory(first), "notes.txt").apply { writeText("Keep my notes") }
        store.save(ProjectsState(listOf(first, second), first.id))

        store.save(ProjectsState(listOf(first, second), second.id))
        val restored = ProjectStore(context, storage = AgentStorage(context.filesDir)).load()

        assertEquals("Second", restored.selected?.name)
        assertEquals("second-session", restored.selected?.sessionId)
        assertEquals("first-session", restored.projects.single { it.id == first.id }.sessionId)
        assertEquals("Keep my notes", note.readText())
    }

    @Test
    fun invalidProjectNamesAndFoldersDoNotCreateFiles() {
        val store = ProjectStore(context, storage = AgentStorage(context.filesDir))
        for ((name, folder) in listOf(" " to "folder", "Name" to "bad\u0000folder", "Name" to "../outside", "Name" to "a/b")) {
            assertThrows("name=$name folder=$folder", IllegalArgumentException::class.java) {
                store.create(name, folder, ProjectsState())
            }

            assertFalse(File(temporary.root, "projects").exists())
            assertEquals(emptyList<Project>(), ProjectStore(context, storage = AgentStorage(context.filesDir)).load().projects)
        }
    }

    @Test
    fun creatingAProjectNeverOverwritesAnExistingFolder() {
        val note = File(temporary.root, "projects/existing/notes.txt").apply { parentFile!!.mkdirs(); writeText("Keep my notes") }

        assertThrows(IllegalArgumentException::class.java) { ProjectStore(context, storage = AgentStorage(context.filesDir)).create("Name", "existing", ProjectsState()) }

        assertEquals("Keep my notes", note.readText())
        assertEquals(emptyList<Project>(), ProjectStore(context, storage = AgentStorage(context.filesDir)).load().projects)
    }

    @Test
    fun retryingProjectDeletionDoesNotRemoveOtherProjectsFiles() {
        val store = ProjectStore(context, storage = AgentStorage(context.filesDir))
        val first = store.create("First", "first", ProjectsState())
        val second = store.create("Second", "second", ProjectsState(listOf(first)))
        File(store.directory(first), "nested/notes.txt").apply { parentFile!!.mkdirs(); writeText("Delete this") }
        val retained = File(store.directory(second), "notes.txt").apply { writeText("Keep this") }

        store.deleteDirectory(first)
        store.deleteDirectory(first)

        assertFalse(File(temporary.root, "projects/first").exists())
        assertEquals("Keep this", retained.readText())
    }

    @Test
    fun openingAProjectNeverReplacesAFileWithADirectory() {
        val blocked = File(temporary.root, "projects/blocked").apply { parentFile!!.mkdirs(); writeText("Keep this file") }

        assertThrows(IllegalStateException::class.java) { ProjectStore(context, storage = AgentStorage(context.filesDir)).directory(Project("id", "Project", "blocked")) }

        assertEquals("Keep this file", blocked.readText())
    }

    @Test
    fun aLinkedProjectsRootCannotCreateFilesOutsideProjectAgentStorage() {
        val outside = temporary.newFolder("outside")
        val note = File(outside, "notes.txt").apply { writeText("Keep this") }
        val link = File(temporary.root, "projects")
        Os.symlink(outside.path, link.path)
        try {
            assertThrows(IllegalStateException::class.java) { ProjectStore(context, storage = AgentStorage(context.filesDir)).create("Name", "new", ProjectsState()) }

            assertEquals("Keep this", note.readText())
            assertFalse(File(outside, "new").exists())
        } finally {
            link.delete()
        }
    }
}
