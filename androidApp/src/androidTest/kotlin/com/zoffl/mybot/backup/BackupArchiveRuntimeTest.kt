package com.zoffl.mybot.backup

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import android.system.Os
import androidx.test.core.app.ApplicationProvider
import com.zoffl.mybot.gateway.backup.BackupArchive
import com.zoffl.mybot.gateway.projects.ProjectStore
import com.zoffl.mybot.gateway.runtime.AgentStorage
import com.zoffl.mybot.gateway.runtime.ChatIdentityStore
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.stateful.projects.Project
import com.zoffl.mybot.stateful.projects.ProjectsState
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.appJson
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
            val chat = File(fixture.storage.sessions, "conversation").apply { mkdir() }
            val project = File(fixture.storage.projects, "example").apply { mkdir() }
            File(chat, "attachment.png").writeText("attachment bytes")
            File(chat, "auth.json").writeText("excluded credential")
            File(project, "auth.json").writeText("ordinary project file")
            File(fixture.storage.workspace, "notes.txt").writeText("workspace notes")
            val source = File(chat, "messages.db")
            SQLiteDatabase.openOrCreateDatabase(source, null).use { database ->
                assertTrue(database.enableWriteAheadLogging())
                database.execSQL("CREATE TABLE message (body TEXT NOT NULL)")
                database.execSQL("INSERT INTO message VALUES ('saved conversation')")
                fixture.archive.write(fixture.output).assertSuccess()
                assertMessage(database)
            }
            ZipFile(fixture.output).use { zip ->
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
    fun aLinkedSourcePreservesTheExistingDestination() = runBlocking {
        val fixture = Fixture()
        try {
            val target = File(fixture.storage.workspace, "notes.txt").apply { writeText("workspace notes") }
            Os.symlink(target.path, File(fixture.storage.workspace, "alias.txt").path)
            fixture.archive.write(fixture.output).assertFailure()
            assertEquals("previous destination", fixture.output.readText())
            assertEquals(setOf(fixture.output.name), fixture.cache.list().orEmpty().toSet())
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
        val storage = AgentStorage(app)
        val output = File(cache, "backup.zip").apply { writeText("previous destination") }
        private val projects = mockk<ProjectStore> {
            every { saved() } returns Result.Success(ProjectsState(listOf(Project("Example", "example")), "example"))
        }
        private val identities = mockk<ChatIdentityStore> {
            every { saved() } returns Result.Success("conversation-id")
        }
        val archive = BackupArchive(app, storage, projects, identities, Dispatchers.IO)

        init {
            listOf(storage.sessions, storage.projects, storage.workspace).forEach { assertTrue(it.mkdirs()) }
        }
    }
}
