package com.zoffl.android.bot.projects

import com.zoffl.android.bot.fixtures.mockDispatchers
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.gateway.runtime.AgentStorage
import android.content.Context
import android.content.ContextWrapper
import android.system.Os
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import com.zoffl.android.bot.gateway.projects.ProjectStore
import com.zoffl.android.bot.gateway.projects.StoredProject
import com.zoffl.android.bot.gateway.projects.StoredProjectsSnapshot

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
    fun aProjectWithoutASavedConversationDoesNotReuseAnotherProjectsSession() = runBlocking {
        ProjectStore(context, AgentStorage(context, mockDispatchers(Dispatchers.IO)), mockDispatchers(Dispatchers.IO)).save(StoredProjectsSnapshot(listOf(
            StoredProject("First", "first", " "), StoredProject("Second", "second", "second-session"),
        ), "first")).assertSuccess()

        val restored = ProjectStore(context, AgentStorage(context, mockDispatchers(Dispatchers.IO)), mockDispatchers(Dispatchers.IO)).load().assertSuccess()

        assertEquals("first", restored.selectedFolder)
        assertEquals(null, restored.projects.firstOrNull { it.folder == restored.selectedFolder }?.sessionId)
        assertEquals("second-session", restored.projects.single { it.folder == "second" }.sessionId)
    }

    @Test
    fun changingTheSelectedProjectSurvivesReloadWithoutChangingItsFilesOrConversations() = runBlocking {
        val storage = AgentStorage(context, mockDispatchers(Dispatchers.IO))
        val store = ProjectStore(context, storage, mockDispatchers(Dispatchers.IO))
        val first = store.create("First", "first", emptySet()).assertSuccess().copy(sessionId = "first-session")
        val second = store.create("Second", "second", setOf(first.folder)).assertSuccess().copy(sessionId = "second-session")
        val note = File(storage.projectsDirectory(), "${first.folder}/notes.txt").apply { writeText("Keep my notes") }
        store.save(StoredProjectsSnapshot(listOf(first, second), first.folder)).assertSuccess()

        store.save(StoredProjectsSnapshot(listOf(first, second), second.folder)).assertSuccess()
        val restored = ProjectStore(context, AgentStorage(context, mockDispatchers(Dispatchers.IO)), mockDispatchers(Dispatchers.IO)).load().assertSuccess()
        val selected = restored.projects.firstOrNull { it.folder == restored.selectedFolder }

        assertEquals("Second", selected?.name)
        assertEquals("second-session", selected?.sessionId)
        assertEquals("first-session", restored.projects.single { it.folder == first.folder }.sessionId)
        assertEquals("Keep my notes", note.readText())
    }

    @Test
    fun invalidProjectNamesAndFoldersDoNotCreateFiles() = runBlocking {
        val store = ProjectStore(context, AgentStorage(context, mockDispatchers(Dispatchers.IO)), mockDispatchers(Dispatchers.IO))
        for ((name, folder) in listOf(" " to "folder", "Name" to "bad\u0000folder", "Name" to "../outside", "Name" to "a/b")) {
            store.create(name, folder, emptySet()).assertFailure()

            assertFalse(File(temporary.root, "linux/data/projects").exists())
        }
        assertEquals(emptyList<StoredProject>(), store.load().assertSuccess().projects)
    }

    @Test
    fun creatingAProjectNeverOverwritesAnExistingFolder() = runBlocking {
        val note = File(temporary.root, "linux/data/projects/existing/notes.txt").apply { parentFile!!.mkdirs(); writeText("Keep my notes") }

        ProjectStore(context, AgentStorage(context, mockDispatchers(Dispatchers.IO)), mockDispatchers(Dispatchers.IO)).create("Name", "existing", emptySet()).assertFailure()

        assertEquals("Keep my notes", note.readText())
        assertEquals(emptyList<StoredProject>(), ProjectStore(context, AgentStorage(context, mockDispatchers(Dispatchers.IO)), mockDispatchers(Dispatchers.IO)).load().assertSuccess().projects)
    }

    @Test
    fun retryingProjectDeletionDoesNotRemoveOtherProjectsFiles() = runBlocking {
        val storage = AgentStorage(context, mockDispatchers(Dispatchers.IO))
        val store = ProjectStore(context, storage, mockDispatchers(Dispatchers.IO))
        val first = store.create("First", "first", emptySet()).assertSuccess()
        val second = store.create("Second", "second", setOf(first.folder)).assertSuccess()
        File(storage.projectsDirectory(), "${first.folder}/nested/notes.txt").apply { parentFile!!.mkdirs(); writeText("Delete this") }
        val retained = File(storage.projectsDirectory(), "${second.folder}/notes.txt").apply { writeText("Keep this") }

        store.deleteDirectory(first.folder).assertSuccess()
        store.deleteDirectory(first.folder).assertSuccess()

        assertFalse(File(temporary.root, "linux/data/projects/first").exists())
        assertEquals("Keep this", retained.readText())
    }

    @Test
    fun openingAProjectNeverReplacesAFileWithADirectory() = runBlocking {
        val blocked = File(temporary.root, "linux/data/projects/blocked").apply { parentFile!!.mkdirs(); writeText("Keep this file") }

        ProjectStore(context, AgentStorage(context, mockDispatchers(Dispatchers.IO)), mockDispatchers(Dispatchers.IO)).ensureProjectDirectory("blocked").assertFailure()

        assertEquals("Keep this file", blocked.readText())
    }

    @Test
    fun aLinkedProjectsRootCannotCreateFilesOutsideProjectAgentStorage() = runBlocking {
        val outside = temporary.newFolder("outside")
        val note = File(outside, "notes.txt").apply { writeText("Keep this") }
        val link = File(temporary.root, "linux/data/projects")
        check(link.parentFile!!.mkdirs())
        Os.symlink(outside.path, link.path)
        try {
            ProjectStore(context, AgentStorage(context, mockDispatchers(Dispatchers.IO)), mockDispatchers(Dispatchers.IO)).create("Name", "new", emptySet()).assertFailure()

            assertEquals("Keep this", note.readText())
            assertFalse(File(outside, "new").exists())
        } finally {
            link.delete()
        }
    }
}
