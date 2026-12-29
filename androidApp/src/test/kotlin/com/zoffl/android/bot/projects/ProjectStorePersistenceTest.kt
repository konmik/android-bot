package com.zoffl.android.bot.projects

import com.zoffl.android.bot.fixtures.mockDispatchers
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import com.zoffl.android.bot.gateway.projects.ProjectStore
import com.zoffl.android.bot.gateway.projects.StoredProject
import com.zoffl.android.bot.gateway.projects.StoredProjectsSnapshot
import com.zoffl.android.bot.gateway.runtime.AgentStorage
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import java.io.File
import java.io.IOException
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ProjectStorePersistenceTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun mockContext(): Context = mockk {
        every { filesDir } returns temporary.root
        every { getString(any()) } answers { RuntimeEnvironment.getApplication().getString(firstArg()) }
    }

    @Test
    fun instructionsAreOptionalAndFollowTheProjectFile() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val context = mockContext()
        val storage = AgentStorage(context, mockDispatchers(dispatcher))
        val store = ProjectStore(context, storage, mockDispatchers(dispatcher))
        store.ensureProjectDirectory("notes").assertSuccess()
        val instructions = File(File(storage.projectsDirectory(), "notes"), "AGENTS.md")

        assertNull(store.readInstructions("notes").assertSuccess())
        val markdown = "# Notes\n\n- Review one task at a time.\n"
        instructions.writeText(markdown)
        assertEquals(markdown, store.readInstructions("notes").assertSuccess())

        check(instructions.delete())
        check(instructions.mkdir())
        store.readInstructions("notes").assertFailure()
        store.readInstructions("../outside").assertFailure()
    }

    @Test
    fun reportsFailureWhenPreferencesCannotBeOpened() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val context = spyk(ContextWrapper(RuntimeEnvironment.getApplication())) {
            every { getSharedPreferences(any(), any()) } throws IOException("Storage unavailable.")
        }
        val store = ProjectStore(context, storage = AgentStorage(context, mockDispatchers(dispatcher)), dispatchers = mockDispatchers(dispatcher))
        assertEquals("Storage unavailable.", store.save(StoredProjectsSnapshot()).assertFailure())
    }

    @Test
    fun creatingProjectStoreDoesNotReadPreferencesOrFolderSessions() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val context = mockContext()
        val storage = AgentStorage(context, mockDispatchers(dispatcher))
        storage.sessionsDirectory().mkdirs()
        val index = File(storage.sessionsDirectory(), "folders.json").apply { writeText("corrupt") }

        val store = ProjectStore(context, storage, mockDispatchers(dispatcher))

        verify(exactly = 0) { context.getSharedPreferences(any(), any()) }
        store.ensureSessionIdForCwd("/projects/notes/sub").assertFailure()
        assertEquals("corrupt", index.readText())
    }

    @Test
    fun createCreatesFolderAtomicallyAndRejectsExistingDirectory() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val context = mockContext()
        val storage = AgentStorage(context, mockDispatchers(dispatcher))
        val store = ProjectStore(context, storage, mockDispatchers(dispatcher))

        val created = store.create("Alpha", "alpha", emptySet()).assertSuccess()
        assertEquals("Alpha", created.name)
        assertEquals("alpha", created.folder)
        assertEquals("This folder already exists.", store.create("Alpha Copy", "alpha", emptySet()).assertFailure())
    }

    @Test
    fun loadDoesNotPrepareStorageAndFolderSessionsCreateParentDirectoriesOnWrite() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val context = spyk(ContextWrapper(RuntimeEnvironment.getApplication())) {
            every { filesDir } returns temporary.root
        }
        val storage = AgentStorage(context, mockDispatchers(dispatcher))
        val store = ProjectStore(context, storage, mockDispatchers(dispatcher))

        store.load().assertSuccess()
        assertFalse(File(temporary.root, "linux").exists())

        val id = store.ensureSessionIdForCwd("/projects/alpha").assertSuccess()
        assertTrue(id.isNotBlank())
        assertEquals(id, store.sessionIdsForCwd("/projects/alpha").assertSuccess().firstOrNull())
    }

    @Test
    fun sessionIdsForCwdCollectsPrimaryAndSubfolderSessionsDistinctlyAndPropagatesErrors() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("linux-projects", Context.MODE_PRIVATE).edit().clear().commit()
        val context = spyk(ContextWrapper(app)) {
            every { filesDir } returns temporary.root
        }
        val storage = AgentStorage(context, mockDispatchers(dispatcher))
        val store = ProjectStore(context, storage, mockDispatchers(dispatcher))

        assertEquals(emptyList<String>(), store.sessionIdsForCwd("/projects/alpha").assertSuccess())

        store.save(
            StoredProjectsSnapshot(
                projects = listOf(StoredProject("Alpha", "alpha", "primary-alpha")),
                selectedFolder = "alpha",
            ),
        ).assertSuccess()
        storage.sessionsDirectory().mkdirs()
        File(storage.sessionsDirectory(), "folders.json").writeText(
            """{"/projects/alpha":"primary-alpha","/projects/alpha/sub":"sub-1","/projects/alpha/sub/deep":"sub-2","/projects/alpha-other":"other"}""",
        )

        val reloaded = ProjectStore(context, storage, mockDispatchers(dispatcher))
        assertEquals(
            listOf("primary-alpha", "sub-1", "sub-2"),
            reloaded.sessionIdsForCwd("/projects/alpha").assertSuccess(),
        )

        File(storage.sessionsDirectory(), "folders.json").writeText("corrupt")
        val corruptFolderStore = ProjectStore(context, storage, mockDispatchers(dispatcher))
        corruptFolderStore.sessionIdsForCwd("/projects/alpha").assertFailure()

        val failingContext = spyk(ContextWrapper(app)) {
            every { filesDir } returns temporary.root
            every { getSharedPreferences(any(), any()) } throws IOException("Prefs failed")
        }
        val failingStore = ProjectStore(failingContext, AgentStorage(failingContext, mockDispatchers(dispatcher)), mockDispatchers(dispatcher))
        failingStore.sessionIdsForCwd("/projects/alpha").assertFailure()
    }
}
