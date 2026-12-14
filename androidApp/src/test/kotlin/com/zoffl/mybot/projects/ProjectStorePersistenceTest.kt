package com.zoffl.mybot.projects

import android.content.Context

import io.mockk.*
import android.app.Application
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.gateway.runtime.AgentStorage
import java.io.File
import java.io.IOException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import com.zoffl.mybot.gateway.projects.ProjectStore
import com.zoffl.mybot.stateful.projects.Project
import com.zoffl.mybot.stateful.projects.ProjectsState

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ProjectStorePersistenceTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun instructionsAreOptionalAndFollowTheProjectFile() = runTest {
        val context = mockk<Context> { every { filesDir } returns temporary.root }
        val store = ProjectStore(context, AgentStorage(context))
        val project = Project("Notes", "notes")
        val directory = store.directory(project).assertSuccess()
        val instructions = File(directory, "AGENTS.md")

        assertNull(store.readInstructions(project).assertSuccess())
        val markdown = "# Notes\n\n- Review one task at a time.\n"
        instructions.writeText(markdown)
        assertEquals(markdown, store.readInstructions(project).assertSuccess())

        check(instructions.delete())
        check(instructions.mkdir())
        store.readInstructions(project).assertFailure()
        store.readInstructions(project.copy(folder = "../outside")).assertFailure()
    }

    @Test
    fun reportsFailureWhenPreferencesCannotBeOpened() {
        val context = spyk(ContextWrapper(RuntimeEnvironment.getApplication())) {
            every { getSharedPreferences(any(), any()) } throws IOException("Storage unavailable.")
        }
        val store = ProjectStore(context, storage = AgentStorage(context))
        assertEquals("Storage unavailable.", store.save(ProjectsState()).assertFailure())
    }

    @Test
    fun creatingProjectStoreDoesNotReadPreferencesOrFolderSessions() {
        val context = mockk<Context> { every { filesDir } returns temporary.root }
        val storage = AgentStorage(context)
        storage.sessions.mkdirs()
        val index = File(storage.sessions, "folders.json").apply { writeText("corrupt") }

        val store = ProjectStore(context, storage)

        verify(exactly = 0) { context.getSharedPreferences(any(), any()) }
        store.ensureFolderSessionId("/projects/notes").assertFailure()
        assertEquals("corrupt", index.readText())
    }
}
