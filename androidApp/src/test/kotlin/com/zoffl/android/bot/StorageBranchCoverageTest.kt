package com.zoffl.android.bot

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.SharedPreferences.Editor
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabase.OpenParams
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.fixtures.releaseAtomicFileMocks
import com.zoffl.android.bot.fixtures.replaceAtomicFileWrites
import com.zoffl.android.bot.gateway.backup.BackupArchive
import com.zoffl.android.bot.gateway.projects.ProjectStore
import com.zoffl.android.bot.gateway.projects.StoredProject
import com.zoffl.android.bot.gateway.projects.StoredProjectsSnapshot
import com.zoffl.android.bot.gateway.runtime.AgentStorage
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.util.Result
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.spyk
import io.mockk.unmockkStatic
import java.io.File
import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class StorageBranchCoverageTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun mockAtomicFileWrites() = replaceAtomicFileWrites()

        @JvmStatic
        @AfterClass
        fun unmockAtomicFileWrites() = releaseAtomicFileMocks()
    }

    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun backupArchiveReportsMetadataFailuresInvalidDefaultSessionAndExceptions() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val filesDir = temporary.newFolder()
        val cacheDir = temporary.newFolder()
        val app = mockk<Application> {
            every { this@mockk.filesDir } returns filesDir
            every { this@mockk.cacheDir } returns cacheDir
        }
        val storage = AgentStorage(app, mockDispatchers(dispatcher))
        val projects = mockk<ProjectStore>()
        val archive = BackupArchive(app, storage, projects, mockDispatchers(dispatcher))

        coEvery { projects.saved() } returns Result.Failure("Saved failed")
        assertEquals("Saved failed", archive.create().assertFailure())

        coEvery { projects.saved() } returns Result.Success(StoredProjectsSnapshot())
        coEvery { projects.savedChatSessionId() } returns Result.Failure("Chat id failed")
        assertEquals("Chat id failed", archive.create().assertFailure())

        coEvery { projects.savedChatSessionId() } returns Result.Success("../bad")
        assertEquals("Invalid conversation ID in backup metadata.", archive.create().assertFailure())

        coEvery { projects.saved() } throws IOException("Disk read error")
        assertEquals("Disk read error", archive.create().assertFailure())

        coEvery { projects.saved() } throws IOException()
        assertEquals("Could not create the backup archive.", archive.create().assertFailure())
    }

    @Test
    fun backupArchiveValidatesSourceRootAndArchiveDestination() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val filesDir = temporary.newFolder()
        var cacheDir = temporary.newFolder()
        val app = mockk<Application> {
            every { this@mockk.filesDir } returns filesDir
            every { this@mockk.cacheDir } answers { cacheDir }
        }
        val projects = mockk<ProjectStore> {
            coEvery { saved() } returns Result.Success(StoredProjectsSnapshot())
            coEvery { savedChatSessionId() } returns Result.Success(null)
        }
        val wrongStorage = mockk<AgentStorage> {
            every { dataDirectory() } returns File(filesDir, "other/data")
        }
        val wrongRootArchive = BackupArchive(app, wrongStorage, projects, mockDispatchers(dispatcher))
        assertEquals("Invalid backup source directory.", wrongRootArchive.create().assertFailure())

        val storage = AgentStorage(app, mockDispatchers(dispatcher))
        val archive = BackupArchive(app, storage, projects, mockDispatchers(dispatcher))
        val dataFile = File(filesDir, "linux/data").apply {
            parentFile?.mkdirs()
            writeText("not a directory")
        }
        assertEquals("Invalid backup source directory.", archive.create().assertFailure())
        assertTrue(dataFile.delete())

        cacheDir = File(temporary.root, "missing-cache-dir")
        assertEquals("Invalid archive destination.", archive.create().assertFailure())

        val cacheFile = temporary.newFile("cache-as-file")
        cacheDir = cacheFile
        assertEquals("Invalid archive destination.", archive.create().assertFailure())
    }

    @Test
    fun backupArchiveRejectsInvalidDatabaseSidecarAndFinalizationFailures() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val filesDir = temporary.newFolder()
        val cacheDir = temporary.newFolder()
        val app = mockk<Application> {
            every { this@mockk.filesDir } returns filesDir
            every { this@mockk.cacheDir } returns cacheDir
        }
        val storage = AgentStorage(app, mockDispatchers(dispatcher)).also { it.prepare().assertSuccess() }
        val projects = mockk<ProjectStore> {
            coEvery { saved() } returns Result.Success(StoredProjectsSnapshot())
            coEvery { savedChatSessionId() } returns Result.Success(null)
        }
        val archive = BackupArchive(app, storage, projects, mockDispatchers(dispatcher))

        val sub = File(storage.workspaceDirectory(), "sub").apply { mkdirs() }
        val dbFile = File(sub, "test.db").apply { writeBytes("SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)) }
        val walDir = File(sub, "test.db-wal").apply { mkdirs() }
        assertEquals("Invalid database sidecar.", archive.create().assertFailure())

        assertTrue(walDir.delete())
        File(sub, "test.db-wal").writeText("wal-content")
        assertTrue(dbFile.exists())

        mockkStatic(SQLiteDatabase::class)
        try {
            val emptyCursor = mockk<Cursor>(relaxUnitFun = true) {
                every { moveToFirst() } returns false
            }
            val dbWithEmptyCursor = mockk<SQLiteDatabase>(relaxUnitFun = true) {
                every { rawQuery("PRAGMA journal_mode=DELETE", null) } returns emptyCursor
            }
            every { SQLiteDatabase.openDatabase(any<File>(), any<OpenParams>()) } returns dbWithEmptyCursor
            assertEquals("Could not finish the database snapshot.", archive.create().assertFailure())

            val walCursor = mockk<Cursor>(relaxUnitFun = true) {
                every { moveToFirst() } returns true
                every { getString(0) } returns "wal"
            }
            val dbWithWalCursor = mockk<SQLiteDatabase>(relaxUnitFun = true) {
                every { rawQuery("PRAGMA journal_mode=DELETE", null) } returns walCursor
            }
            every { SQLiteDatabase.openDatabase(any<File>(), any<OpenParams>()) } returns dbWithWalCursor
            assertEquals("Could not finish the database snapshot.", archive.create().assertFailure())
        } finally {
            unmockkStatic(SQLiteDatabase::class)
        }
    }

    @Test
    fun backupArchiveDeletesUnpublishedOutputWhenScratchCleanupFails() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val filesDir = temporary.newFolder()
        val cacheDir = temporary.newFolder()
        val app = mockk<Application> {
            every { this@mockk.filesDir } returns filesDir
            every { this@mockk.cacheDir } returns cacheDir
        }
        val storage = AgentStorage(app, mockDispatchers(dispatcher)).also { it.prepare().assertSuccess() }
        val projects = mockk<ProjectStore> {
            coEvery { saved() } returns Result.Success(StoredProjectsSnapshot())
            coEvery { savedChatSessionId() } returns Result.Success(null)
        }
        val archive = BackupArchive(app, storage, projects, mockDispatchers(dispatcher))
        File(storage.workspaceDirectory(), "test.db").writeBytes("SQLite format 3\u0000".toByteArray(Charsets.US_ASCII))

        var scratchDir: File? = null
        mockkStatic(SQLiteDatabase::class)
        try {
            val cursor = mockk<Cursor>(relaxUnitFun = true) {
                every { moveToFirst() } returns true
                every { getString(0) } returns "delete"
            }
            val db = mockk<SQLiteDatabase>(relaxUnitFun = true) {
                every { rawQuery("PRAGMA journal_mode=DELETE", null) } returns cursor
            }
            every { SQLiteDatabase.openDatabase(any<File>(), any<OpenParams>()) } answers {
                val snapshotFile = firstArg<File>()
                scratchDir = snapshotFile.parentFile
                File(snapshotFile.parentFile, "stuck").apply {
                    mkdirs()
                    File(this, "nested.txt").writeText("blocks-delete")
                }
                db
            }

            assertTrue(archive.create().assertFailure().isNotBlank())
            assertFalse(cacheDir.listFiles().orEmpty().any { it.name.endsWith(".zip") })
        } finally {
            unmockkStatic(SQLiteDatabase::class)
            scratchDir?.deleteRecursively()
        }
    }

    private fun mockProjectContext(dir: File, configure: Context.() -> Unit = {}): Context = mockk {
        every { filesDir } returns dir
        every { getString(any()) } answers { RuntimeEnvironment.getApplication().getString(firstArg()) }
        configure()
    }

    @Test
    fun projectStoreCreateValidatesNamesFoldersDuplicatesAndRootCollisions() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val filesDir = temporary.newFolder()
        val context = mockProjectContext(filesDir)
        val storage = AgentStorage(context, mockDispatchers(dispatcher))
        val store = ProjectStore(context, storage, mockDispatchers(dispatcher))

        assertEquals("Enter a project name.", store.create("   ", "valid", emptySet()).assertFailure())
        for (folder in listOf("", ".", "..", "a/b", "a\\b", "a\u0007b")) {
            assertEquals("Enter a single folder name.", store.create("Valid", folder, emptySet()).assertFailure())
        }
        assertEquals(
            "This folder already belongs to a project.",
            store.create("Valid", "taken", setOf("taken")).assertFailure(),
        )

        val blockedRoot = storage.projectsDirectory().apply {
            parentFile?.mkdirs()
            writeText("regular file blocks root directory")
        }
        assertTrue(blockedRoot.isFile)
        assertTrue(store.create("Valid", "alpha", emptySet()).assertFailure().isNotBlank())
    }

    @Test
    fun projectStoreResolvesAndAssignsSessionIdsAcrossWorkspaceProjectsAndFolders() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val filesDir = temporary.newFolder()
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("linux-projects", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("agent-environment", Context.MODE_PRIVATE).edit().clear().commit()
        val context = spyk(ContextWrapper(app)) {
            every { this@spyk.filesDir } returns filesDir
        }
        val storage = AgentStorage(context, mockDispatchers(dispatcher)).also { it.prepare().assertSuccess() }
        val store = ProjectStore(context, storage, mockDispatchers(dispatcher))

        assertNull(store.sessionIdsForCwd("/workspace").assertSuccess().firstOrNull())
        val chatId = store.ensureSessionIdForCwd("/workspace").assertSuccess()
        assertEquals(chatId, store.sessionIdsForCwd("/workspace").assertSuccess().firstOrNull())

        store.save(
            StoredProjectsSnapshot(
                projects = listOf(
                    StoredProject("First", "first", "first-id"),
                    StoredProject("Second", "second", "   "),
                ),
                selectedFolder = "first",
            ),
        ).assertSuccess()

        assertEquals("first-id", store.sessionIdsForCwd("/projects/first").assertSuccess().firstOrNull())
        assertNull(store.sessionIdsForCwd("/projects/second").assertSuccess().firstOrNull())
        assertNull(store.sessionIdsForCwd("/projects/missing").assertSuccess().firstOrNull())
        assertNull(store.sessionIdsForCwd("/projects/").assertSuccess().firstOrNull())
        assertNull(store.sessionIdsForCwd("/projects/first/nested").assertSuccess().firstOrNull())

        assertEquals("first-id", store.ensureSessionIdForCwd("/projects/first").assertSuccess())
        val assigned = store.ensureSessionIdForCwd("/projects/second").assertSuccess()
        assertTrue(assigned.isNotBlank())
        assertEquals(assigned, store.sessionIdsForCwd("/projects/second").assertSuccess().firstOrNull())
    }

    @Test
    fun projectStoreReportsPreferenceReadWriteAndFolderSessionFailures() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val filesDir = temporary.newFolder()

        val nullItemsPrefs = mockk<SharedPreferences> {
            every { getString("items", "[]") } returns null
            every { getString("selected-folder", null) } returns null
        }
        val nullItemsContext = mockProjectContext(filesDir) {
            every { getSharedPreferences("linux-projects", Context.MODE_PRIVATE) } returns nullItemsPrefs
        }
        val nullItemsStore = ProjectStore(nullItemsContext, AgentStorage(nullItemsContext, mockDispatchers(dispatcher)), mockDispatchers(dispatcher))
        assertEquals(StoredProjectsSnapshot(), nullItemsStore.saved().assertSuccess())

        val corruptPrefs = mockk<SharedPreferences> {
            every { getString("items", "[]") } returns "not-json"
        }
        val corruptContext = mockProjectContext(filesDir) {
            every { getSharedPreferences("linux-projects", Context.MODE_PRIVATE) } returns corruptPrefs
        }
        val corruptStore = ProjectStore(corruptContext, AgentStorage(corruptContext, mockDispatchers(dispatcher)), mockDispatchers(dispatcher))
        assertTrue(corruptStore.ensureSessionIdForCwd("/projects/alpha").assertFailure().isNotBlank())
        assertTrue(corruptStore.sessionIdsForCwd("/projects/alpha").assertFailure().isNotBlank())

        val failingEditor = mockk<Editor>()
        every { failingEditor.putString(any(), any()) } returns failingEditor
        every { failingEditor.commit() } returns false
        val failingProjectPrefs = mockk<SharedPreferences> {
            every { getString("items", "[]") } returns """[{"name":"Alpha","folder":"alpha"}]"""
            every { edit() } returns failingEditor
        }
        val failingChatPrefs = mockk<SharedPreferences> {
            every { getString("session-id", null) } returns null
            every { edit() } returns failingEditor
        }
        val commitFailContext = mockProjectContext(filesDir) {
            every { getSharedPreferences("linux-projects", Context.MODE_PRIVATE) } returns failingProjectPrefs
            every { getSharedPreferences("agent-environment", Context.MODE_PRIVATE) } returns failingChatPrefs
        }
        val commitFailStore = ProjectStore(commitFailContext, AgentStorage(commitFailContext, mockDispatchers(dispatcher)), mockDispatchers(dispatcher))
        assertEquals("Could not save projects.", commitFailStore.ensureSessionIdForCwd("/projects/alpha").assertFailure())
        assertEquals("Could not save the chat identity.", commitFailStore.ensureSessionIdForCwd("/workspace").assertFailure())

        var chatThrows = 0
        val throwingContext = mockProjectContext(filesDir) {
            every { getSharedPreferences("linux-projects", Context.MODE_PRIVATE) } throws RuntimeException()
            every { getSharedPreferences("agent-environment", Context.MODE_PRIVATE) } answers {
                if (chatThrows++ == 0) throw RuntimeException("chat read failed")
                throw RuntimeException()
            }
        }
        val throwingStore = ProjectStore(throwingContext, AgentStorage(throwingContext, mockDispatchers(dispatcher)), mockDispatchers(dispatcher))
        assertEquals("Could not read projects.", throwingStore.saved().assertFailure())
        assertEquals("Could not save projects.", throwingStore.save(StoredProjectsSnapshot()).assertFailure())
        assertEquals("chat read failed", throwingStore.ensureSessionIdForCwd("/workspace").assertFailure())
        assertEquals("Could not read the chat identity.", throwingStore.ensureSessionIdForCwd("/workspace").assertFailure())

        val folderDir = temporary.newFolder()
        val folderContext = mockProjectContext(folderDir)
        val folderStorage = AgentStorage(folderContext, mockDispatchers(dispatcher)).also { it.prepare().assertSuccess() }
        File(folderStorage.sessionsDirectory(), "folders.json").writeText("corrupt")
        val corruptFolderStore = ProjectStore(folderContext, folderStorage, mockDispatchers(dispatcher))
        assertTrue(corruptFolderStore.sessionIdsForCwd("/projects/alpha/sub").assertFailure().isNotBlank())
        assertTrue(corruptFolderStore.checkFolderSessionsWithin("/projects/alpha").assertFailure().isNotBlank())

        val saveFailDir = temporary.newFolder()
        val saveFailContext = mockProjectContext(saveFailDir)
        val saveFailStorage = AgentStorage(saveFailContext, mockDispatchers(dispatcher)).also { it.prepare().assertSuccess() }
        val saveFailStore = ProjectStore(saveFailContext, saveFailStorage, mockDispatchers(dispatcher))
        saveFailStore.checkFolderSessionsWithin("/workspace").assertSuccess()
        for (name in listOf("folders.json", "folders.json.new", "folders.json.bak")) {
            File(saveFailStorage.sessionsDirectory(), name).apply {
                mkdirs()
                File(this, "blocker").writeText("x")
            }
        }
        assertTrue(saveFailStore.ensureSessionIdForCwd("/workspace/sub").assertFailure().isNotBlank())
    }

    @Test
    fun projectStoreHandlesDirectoryValidationCanonicalErrorsAndDeletion() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val filesDir = temporary.newFolder()
        val context = mockProjectContext(filesDir)
        val storage = AgentStorage(context, mockDispatchers(dispatcher)).also { it.prepare().assertSuccess() }
        val store = ProjectStore(context, storage, mockDispatchers(dispatcher))

        File(storage.projectsDirectory(), "blocked").writeText("file")
        assertEquals("Could not create the project folder.", store.ensureProjectDirectory("blocked").assertFailure())

        store.ensureProjectDirectory("ready").assertSuccess()
        store.ensureProjectDirectory("ready").assertSuccess()
        File(File(storage.projectsDirectory(), "ready"), "nested").apply {
            mkdirs()
            File(this, "note.txt").writeText("hello")
        }
        store.deleteDirectory("ready").assertSuccess()
        assertFalse(File(storage.projectsDirectory(), "ready").exists())
        store.deleteDirectory("missing").assertSuccess()
        assertTrue(store.deleteDirectory("../outside").assertFailure().isNotBlank())
        assertTrue(store.checkProjectDirectory("bad\u0000folder").assertFailure().isNotBlank())
    }
}
