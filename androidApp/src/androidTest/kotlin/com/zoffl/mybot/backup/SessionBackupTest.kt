package com.zoffl.mybot.backup

import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.result.assertFailure
import android.database.sqlite.SQLiteDatabase
import android.system.Os
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.stateful.projects.Project
import com.zoffl.mybot.stateful.projects.ProjectsState
import java.io.File
import java.util.zip.ZipFile
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import com.zoffl.mybot.gateway.backup.createBackupArchive

class SessionBackupTest {
    @Test
    fun linuxBackupRejectsLiveWalThenArchivesTheClosedDatabase() {
        val directory = testDirectory()
        try {
            val source = File(directory, "files").apply { mkdirs() }
            val linux = File(source, "linux/data")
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
                createBackupArchive(source, output, ProjectsState(), "chat").assertFailure()
            }
            createBackupArchive(source, output, ProjectsState(), "chat").assertSuccess()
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
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun archiveIncludesSessionsProjectsWorkspaceAndMetadataButNoAppCredentials() {
        val directory = testDirectory()
        try {
            val source = File(directory, "files").apply { mkdirs() }
            File(source, "linux/data/sessions/session.jsonl").apply { parentFile!!.mkdirs(); writeText("session history") }
            File(source, "linux/data/projects/app/src/main.txt").apply { parentFile!!.mkdirs(); writeText("project code") }
            File(source, "linux/data/projects/empty").mkdirs()
            File(source, "linux/data/workspace/chat.txt").apply { parentFile!!.mkdirs(); writeText("chat workspace") }
            File(source, "pi/agent/auth.json").apply { parentFile!!.mkdirs(); writeText("api secret") }
            File(source, "pi/runtime/main.js").apply { parentFile!!.mkdirs(); writeText("agent runtime") }
            File(source, "pi/agent/auth.json.bak").writeText("backup secret")
            File(source, "pi/agent/auth.json.new").writeText("pending secret")
            File(source, "backup-connection.json").writeText("backup password")
            File(source, "tools/bin/node").apply { parentFile!!.mkdirs(); writeText("runtime") }
            val output = File(directory, "backup.zip")
            val projects = ProjectsState(listOf(Project("id-1", "App", "app", "session-1")), "id-1")
            createBackupArchive(source, output, projects, "chat-session").assertSuccess()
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
            val projects = File(source, "linux/data/projects").apply { mkdirs() }
            val outside = File(directory, "outside").apply { mkdirs() }
            val secret = File(outside, "secret").apply { writeText("secret") }
            val output = File(directory, "backup.zip")
            for (target in listOf(secret, outside)) {
                val link = File(projects, "escape")
                Os.symlink(target.absolutePath, link.absolutePath)
                createBackupArchive(source, output, ProjectsState()).assertFailure()
                assertTrue(link.delete())
            }
            assertTrue(projects.delete())
            Os.symlink(outside.absolutePath, projects.absolutePath)
            createBackupArchive(source, output, ProjectsState()).assertFailure()
            assertTrue(projects.delete())
            val pi = File(source, "linux/data/sessions")
            Os.symlink(outside.absolutePath, pi.absolutePath)
            createBackupArchive(source, output, ProjectsState()).assertFailure()
            assertTrue(pi.delete())
            assertTrue(secret.exists())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun archiveIncludesInternalFileAndDirectoryLinksUnderEachAlias() {
        val directory = testDirectory()
        val links = mutableListOf<File>()
        try {
            val source = File(directory, "files").apply { mkdirs() }
            val projects = File(source, "linux/data/projects").apply { mkdirs() }
            val target = File(projects, "app/source.txt").apply { parentFile!!.mkdirs(); writeText("project code") }
            for ((name, destination) in listOf("source-link" to target, "first" to target.parentFile!!, "second" to target.parentFile!!)) {
                val link = File(projects, name)
                Os.symlink(destination.absolutePath, link.absolutePath)
                links.add(link)
            }
            val output = File(directory, "backup.zip")
            createBackupArchive(source, output, ProjectsState()).assertSuccess()
            ZipFile(output).use { zip ->
                for (name in listOf("projects/app/source.txt", "projects/source-link", "projects/first/source.txt", "projects/second/source.txt")) {
                    assertEquals("project code", zip.getInputStream(zip.getEntry(name)).bufferedReader().use { it.readText() })
                }
            }
        } finally {
            links.forEach { it.delete() }
            directory.deleteRecursively()
        }
    }

    @Test
    fun archiveRejectsDirectoryCyclesAndDanglingLinks() {
        val directory = testDirectory()
        val links = mutableListOf<File>()
        try {
            val source = File(directory, "files").apply { mkdirs() }
            val projects = File(source, "linux/data/projects").apply { mkdirs() }
            val output = File(directory, "backup.zip")
            for (destination in listOf(projects, File(projects, "missing"))) {
                val link = File(projects, "link")
                Os.symlink(destination.absolutePath, link.absolutePath)
                links.add(link)
                createBackupArchive(source, output, ProjectsState()).assertFailure()
                assertTrue(link.delete())
            }
        } finally {
            links.forEach { it.delete() }
            directory.deleteRecursively()
        }
    }

    @Test
    fun archiveExcludesCredentialAndWalLinkTargets() {
        val directory = testDirectory()
        try {
            val source = File(directory, "files").apply { mkdirs() }
            val sessions = File(source, "linux/data/sessions/chat").apply { mkdirs() }
            val excluded = listOf("auth.json", "auth.json.bak", "auth.json.new", "auth.json.previous", "session.sqlite-wal", "session.sqlite-shm")
            for ((index, name) in excluded.withIndex()) {
                val target = File(sessions, name).apply { writeText("secret-$index") }
                Os.symlink(target.absolutePath, File(sessions, "alias-$index").absolutePath)
            }
            val output = File(directory, "backup.zip")
            createBackupArchive(source, output, ProjectsState()).assertSuccess()
            ZipFile(output).use { zip ->
                assertEquals(setOf("projects.json", "sessions/", "sessions/chat/"), zip.entries().asSequence().map { it.name }.toSet())
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun archiveCopiesAClosedDatabaseThroughAnInternalAlias() {
        val directory = testDirectory()
        try {
            val source = File(directory, "files").apply { mkdirs() }
            val database = File(source, "linux/data/sessions/chat/session.sqlite").apply { parentFile!!.mkdirs() }
            Os.symlink(database.absolutePath, File(database.parentFile, "database-link").absolutePath)
            val output = File(directory, "backup.zip")
            SQLiteDatabase.openOrCreateDatabase(database, null).use { live ->
                assertTrue(live.enableWriteAheadLogging())
                live.execSQL("CREATE TABLE messages (content TEXT)")
                live.execSQL("INSERT INTO messages VALUES ('linked conversation')")
                createBackupArchive(source, output, ProjectsState()).assertFailure()
            }
            createBackupArchive(source, output, ProjectsState()).assertSuccess()
            val restored = File(directory, "restored.sqlite")
            ZipFile(output).use { zip ->
                zip.getInputStream(zip.getEntry("sessions/chat/database-link")).use { input -> restored.outputStream().use { input.copyTo(it) } }
            }
            SQLiteDatabase.openDatabase(restored.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                db.rawQuery("SELECT content FROM messages", null).use { assertTrue(it.moveToFirst()); assertEquals("linked conversation", it.getString(0)) }
            }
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
            createBackupArchive(source, output, ProjectsState()).assertSuccess()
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

    private fun testDirectory() = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "backup-test-${System.nanoTime()}").apply { mkdirs() }
}
