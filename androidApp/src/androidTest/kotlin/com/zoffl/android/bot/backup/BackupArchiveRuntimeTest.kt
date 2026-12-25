package com.zoffl.android.bot.backup

import com.zoffl.android.bot.fixtures.mockDispatchers
import android.app.Application
import android.database.sqlite.SQLiteDatabase
import android.system.Os
import androidx.test.core.app.ApplicationProvider
import com.zoffl.android.bot.gateway.backup.BackupArchive
import com.zoffl.android.bot.gateway.projects.ProjectStore
import com.zoffl.android.bot.gateway.projects.StoredProject
import com.zoffl.android.bot.gateway.projects.StoredProjectsSnapshot
import com.zoffl.android.bot.gateway.runtime.AgentStorage
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.appJson
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.util.UUID
import java.util.zip.ZipFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupArchiveRuntimeTest {
    @Test
    fun archivesProjectAndChatDataWithAReadableSqliteSnapshot() = runBlocking {
        val fixture = Fixture()
        try {
            val chat = File(fixture.storage.sessionsDirectory(), "conversation").apply { mkdir() }
            val project = File(fixture.storage.projectsDirectory(), "example").apply { mkdir() }
            File(chat, "attachment.png").writeText("attachment bytes")
            File(chat, "auth.json").writeText("excluded credential")
            File(project, "auth.json").writeText("ordinary project file")
            File(fixture.storage.workspaceDirectory(), "notes.txt").writeText("workspace notes")
            val source = File(chat, "messages.db")
            val output = SQLiteDatabase.openOrCreateDatabase(source, null).use { database ->
                assertTrue(database.enableWriteAheadLogging())
                database.execSQL("CREATE TABLE message (body TEXT NOT NULL)")
                database.execSQL("INSERT INTO message VALUES ('saved conversation')")
                val created = fixture.archive.create().assertSuccess()
                assertMessage(database)
                created
            }
            ZipFile(File(fixture.cache, output.name)).use { zip ->
                assertEquals("workspace notes", zip.text("workspace/notes.txt"))
                assertEquals("attachment bytes", zip.text("sessions/conversation/attachment.png"))
                assertEquals("ordinary project file", zip.text("projects/example/auth.json"))
                assertNull(zip.getEntry("sessions/conversation/auth.json"))
                assertNull(zip.getEntry("sessions/conversation/messages.db-wal"))
                val metadata = appJson.parseToJsonElement(zip.text("projects.json")).jsonObject
                assertEquals("conversation-id", metadata.getValue("defaultSessionId").jsonPrimitive.content)
                assertEquals("example", metadata.getValue("selectedFolder").jsonPrimitive.content)
                val snapshot = File(fixture.cache, "snapshot.db")
                zip.getInputStream(zip.getEntry("sessions/conversation/messages.db")).use { sourceStream ->
                    snapshot.outputStream().use { sourceStream.copyTo(it) }
                }
                SQLiteDatabase.openDatabase(snapshot.path, null, SQLiteDatabase.OPEN_READONLY).use(::assertMessage)
            }
        } finally {
            fixture.root.deleteRecursively()
        }
    }

    @Test
    fun aLinkedSourceLeavesNoArchiveBehind() = runBlocking {
        val fixture = Fixture()
        try {
            val target = File(fixture.storage.workspaceDirectory(), "notes.txt").apply { writeText("workspace notes") }
            Os.symlink(target.path, File(fixture.storage.workspaceDirectory(), "alias.txt").path)
            fixture.archive.create().assertFailure()
            assertEquals(emptySet<String>(), fixture.cache.list().orEmpty().toSet())
        } finally {
            fixture.root.deleteRecursively()
        }
    }

    private fun assertMessage(database: SQLiteDatabase) {
        database.rawQuery("SELECT body FROM message", null).use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals("saved conversation", cursor.getString(0))
        }
    }

    private fun ZipFile.text(name: String): String = getInputStream(getEntry(name)).bufferedReader().use { it.readText() }

    private class Fixture {
        private val context = ApplicationProvider.getApplicationContext<Application>()
        val root = File(context.cacheDir, "backup-test-${UUID.randomUUID()}").apply { mkdir() }
        val cache = File(root, "cache").apply { mkdir() }
        private val files = File(root, "files").apply { mkdir() }
        private val app = mockk<Application> {
            every { cacheDir } returns cache
            every { filesDir } returns files
        }
        val storage = AgentStorage(app, mockDispatchers(Dispatchers.IO))
        private val projects = mockk<ProjectStore> {
            coEvery { saved() } returns Result.Success(StoredProjectsSnapshot(listOf(StoredProject("Example", "example")), "example"))
            coEvery { savedChatSessionId() } returns Result.Success("conversation-id")
        }
        val archive = BackupArchive(app, storage, projects, mockDispatchers(Dispatchers.IO))

        init {
            listOf(storage.sessionsDirectory(), storage.projectsDirectory(), storage.workspaceDirectory()).forEach { assertTrue(it.mkdirs()) }
        }
    }
}
