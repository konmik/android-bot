package com.zoffl.mybot.backup

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import android.system.Os
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.projects.Project
import com.zoffl.mybot.projects.ProjectsState
import com.zoffl.mybot.settings.BackupConnection
import com.zoffl.mybot.settings.BackupProtocol
import java.io.File
import java.util.zip.ZipFile
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class SessionBackupTest {
    @Test
    fun linuxBackupSnapshotsLiveWalAndExcludesCredentialsAndRuntime() {
        val directory = testDirectory()
        try {
            val source = File(directory, "files").apply { mkdirs() }
            val linux = File(source, "linux/rootfs")
            val database = File(linux, "sessions/chat/session.sqlite").apply { parentFile!!.mkdirs() }
            File(database.parentFile, "auth.json").writeText("provider secret")
            File(linux, "usr/bin/node").apply { parentFile!!.mkdirs(); writeText("runtime") }
            File(linux, "workspace/hello.py").apply { parentFile!!.mkdirs(); writeText("print(1024)") }
            File(linux, "projects/demo/source.txt").apply { parentFile!!.mkdirs(); writeText("project") }
            File(source, "pi/sessions/old.jsonl").apply { parentFile!!.mkdirs(); writeText("old backend") }
            val output = File(directory, "backup.zip")
            SQLiteDatabase.openOrCreateDatabase(database, null).use { live ->
                assertTrue(live.enableWriteAheadLogging())
                live.execSQL("CREATE TABLE messages (content TEXT)")
                live.execSQL("INSERT INTO messages VALUES ('actual conversation')")
                assertTrue(File(database.path + "-wal").isFile)
                createBackupArchive(source, output, ProjectsState(), "chat", embeddedLinux = true)
                ZipFile(output).use { zip ->
                    val names = zip.entries().asSequence().map { it.name }.toSet()
                    assertFalse(names.any { it.endsWith("-wal") || it.endsWith("-shm") || "auth.json" in it || "usr/" in it || "old.jsonl" in it })
                    assertTrue("workspace/hello.py" in names)
                    assertTrue("projects/demo/source.txt" in names)
                    val metadata = JSONObject(zip.getInputStream(zip.getEntry("projects.json")).bufferedReader().use { it.readText() })
                    assertEquals("embedded-linux", metadata.getString("runtime"))
                    val restored = File(directory, "restored.sqlite")
                    zip.getInputStream(zip.getEntry("sessions/chat/session.sqlite")).use { input -> restored.outputStream().use { input.copyTo(it) } }
                    SQLiteDatabase.openDatabase(restored.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                        db.rawQuery("PRAGMA integrity_check", null).use { assertTrue(it.moveToFirst()); assertEquals("ok", it.getString(0)) }
                        db.rawQuery("SELECT content FROM messages", null).use { assertTrue(it.moveToFirst()); assertEquals("actual conversation", it.getString(0)) }
                    }
                }
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun archiveIncludesSessionsProjectsWorkspaceAndMetadataButNoAppCredentials() {
        val directory = testDirectory()
        try {
            val source = File(directory, "files").apply { mkdirs() }
            File(source, "pi/sessions/session.jsonl").apply { parentFile!!.mkdirs(); writeText("session history") }
            File(source, "projects/app/src/main.txt").apply { parentFile!!.mkdirs(); writeText("project code") }
            File(source, "projects/empty").mkdirs()
            File(source, "workspace/chat.txt").apply { parentFile!!.mkdirs(); writeText("chat workspace") }
            File(source, "pi/agent/auth.json").apply { parentFile!!.mkdirs(); writeText("api secret") }
            File(source, "pi/runtime/main.js").apply { parentFile!!.mkdirs(); writeText("agent runtime") }
            File(source, "pi/agent/auth.json.bak").writeText("backup secret")
            File(source, "pi/agent/auth.json.new").writeText("pending secret")
            File(source, "backup-connection.json").writeText("backup password")
            File(source, "tools/bin/node").apply { parentFile!!.mkdirs(); writeText("runtime") }
            val output = File(directory, "backup.zip")
            val projects = ProjectsState(listOf(Project("id-1", "App", "app", "session-1")), "id-1")
            createBackupArchive(source, output, projects, "chat-session")
            ZipFile(output).use { zip ->
                val entries = zip.entries().asSequence().associateBy { it.name }
                assertEquals(setOf("projects.json", "sessions/", "sessions/session.jsonl", "projects/", "projects/app/",
                    "projects/app/src/", "projects/app/src/main.txt", "projects/empty/", "workspace/", "workspace/chat.txt"), entries.keys)
                assertEquals("session history", zip.getInputStream(entries.getValue("sessions/session.jsonl")).bufferedReader().use { it.readText() })
                assertEquals("project code", zip.getInputStream(entries.getValue("projects/app/src/main.txt")).bufferedReader().use { it.readText() })
                val metadata = JSONObject(zip.getInputStream(entries.getValue("projects.json")).bufferedReader().use { it.readText() })
                assertEquals("id-1", metadata.getString("selectedId"))
                assertEquals("chat-session", metadata.getString("defaultSessionId"))
                assertEquals("session-1", metadata.getJSONArray("projects").getJSONObject(0).getString("sessionId"))
                assertTrue(entries.getValue("projects/empty/").isDirectory)
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun archiveRejectsSymlinkFilesFoldersAndRoots() {
        val directory = testDirectory()
        try {
            val source = File(directory, "files").apply { mkdirs() }
            val projects = File(source, "projects").apply { mkdirs() }
            val outside = File(directory, "outside").apply { mkdirs() }
            val secret = File(outside, "secret").apply { writeText("secret") }
            val output = File(directory, "backup.zip")
            for (target in listOf(secret, outside)) {
                val link = File(projects, "escape")
                Os.symlink(target.absolutePath, link.absolutePath)
                assertTrue(runCatching { createBackupArchive(source, output, ProjectsState()) }.isFailure)
                assertTrue(link.delete())
            }
            assertTrue(projects.delete())
            Os.symlink(outside.absolutePath, projects.absolutePath)
            assertTrue(runCatching { createBackupArchive(source, output, ProjectsState()) }.isFailure)
            assertTrue(projects.delete())
            val pi = File(source, "pi")
            Os.symlink(outside.absolutePath, pi.absolutePath)
            assertTrue(runCatching { createBackupArchive(source, output, ProjectsState()) }.isFailure)
            assertTrue(pi.delete())
            assertTrue(secret.exists())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun emptyAppHasRestorableEmptyMetadata() {
        val directory = testDirectory()
        try {
            val source = File(directory, "files").apply { mkdirs() }
            val output = File(directory, "backup.zip")
            createBackupArchive(source, output, ProjectsState())
            ZipFile(output).use { zip ->
                val metadata = JSONObject(zip.getInputStream(zip.getEntry("projects.json")).bufferedReader().use { it.readText() })
                assertEquals(0, metadata.getJSONArray("projects").length())
                assertTrue(metadata.isNull("selectedId"))
                assertTrue(metadata.isNull("defaultSessionId"))
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun uploadsArchiveToConfiguredServer() = runBlocking<Unit> {
        val arguments = InstrumentationRegistry.getArguments()
        val host = arguments.getString("ftpHost").orEmpty()
        assumeTrue("Remote backup verification needs instrumentation connection arguments.", host.isNotBlank())
        val protocol = BackupProtocol.valueOf(arguments.getString("protocol") ?: "SFTP")
        val connection = BackupConnection(host, arguments.getString("ftpPort") ?: if (protocol == BackupProtocol.SFTP) "22" else "21",
            arguments.getString("ftpUser").orEmpty(), arguments.getString("ftpPassword").orEmpty(),
            arguments.getString("ftpFolder") ?: "/", protocol)
        val application = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val session = File(application.filesDir, "pi/sessions/backup-verification.jsonl")
        val project = File(application.filesDir, "projects/backup-verification/source.txt")
        session.parentFile!!.mkdirs()
        project.parentFile!!.mkdirs()
        session.writeText("backup verification session")
        project.writeText("backup verification project")
        try {
            val projects = ProjectsState(listOf(Project("backup-verification", "Backup verification", "backup-verification", "verification-session")), "backup-verification")
            val filename = SessionBackup(application).upload(connection, projects, "verification-chat")
            assertTrue(filename.startsWith("backup-") && filename.endsWith(".zip"))
            assertFalse(File(application.cacheDir, filename).exists())
            Log.i("SessionBackupTest", "Uploaded $filename")
        } finally {
            session.delete()
            project.delete()
            project.parentFile!!.delete()
        }
    }

    private fun testDirectory() = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "backup-test-${System.nanoTime()}").apply { mkdirs() }
}
