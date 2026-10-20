package com.zoffl.mybot.backup

import android.app.Application
import android.database.sqlite.SQLiteException
import android.system.Os
import com.jcraft.jsch.JSchException
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.projects.ProjectsState
import com.zoffl.mybot.settings.BackupConnection
import java.io.File
import java.net.ConnectException
import java.net.ServerSocket
import java.util.UUID
import java.util.zip.ZipFile
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupFailureTest {
    @Test
    fun archiveExcludesEverySessionCredentialCopyButKeepsProjectFilesWithTheSameNames() {
        val directory = directory()
        try {
            val files = File(directory, "files").apply { mkdirs() }
            val names = listOf("auth.json", "auth.json.bak", "auth.json.new", "auth.json.previous")
            for (name in names) {
                File(files, "linux/data/sessions/chat/$name").apply { parentFile!!.mkdirs(); writeText("secret") }
                File(files, "linux/data/projects/demo/$name").apply { parentFile!!.mkdirs(); writeText("project content") }
            }
            for (name in listOf("state.sqlite-wal", "state.sqlite-shm")) {
                File(files, "linux/data/sessions/chat/$name").writeText("journal")
            }
            val output = File(directory, "backup.zip")
            createBackupArchive(files, output, ProjectsState())
            ZipFile(output).use { zip ->
                val entries = zip.entries().asSequence().map { it.name }.toSet()
                assertEquals(setOf("sessions/", "sessions/chat/"), entries.filter { it.startsWith("sessions/") }.toSet())
                for (name in names) {
                    assertEquals("project content", zip.getInputStream(zip.getEntry("projects/demo/$name")).bufferedReader().use { it.readText() })
                }
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun archiveRejectsUnsupportedFileNames() {
        val directory = directory()
        try {
            val files = File(directory, "files").apply { mkdirs() }
            val source = File(files, "linux/data/projects/a\\b").apply { parentFile!!.mkdirs(); writeText("keep") }
            assertThrows(IllegalStateException::class.java) {
                createBackupArchive(files, File(directory, "backup.zip"), ProjectsState())
            }
            assertEquals("keep", source.readText())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun archiveRejectsLinkedStorageParentsAndSourcesOutsideAppStorage() {
        for (linkParent in listOf("linux", "linux/data")) {
            val directory = directory()
            try {
                val files = File(directory, "files").apply { mkdirs() }
                val outside = File(directory, "outside").apply { mkdirs() }
                val linked = File(files, linkParent).apply { parentFile!!.mkdirs() }
                val source = File(outside, if (linkParent == "linux") "data/sessions/keep" else "sessions/keep")
                source.parentFile!!.mkdirs()
                source.writeText("keep")
                Os.symlink(outside.absolutePath, linked.absolutePath)
                assertThrows(IllegalStateException::class.java) {
                    createBackupArchive(files, File(directory, "backup.zip"), ProjectsState())
                }
                assertEquals("keep", source.readText())
                assertTrue(linked.delete())
            } finally {
                directory.deleteRecursively()
            }
        }
    }

    @Test
    fun corruptSessionDatabaseFailsWithoutLeavingATemporarySnapshot() {
        val directory = directory()
        try {
            val files = File(directory, "files").apply { mkdirs() }
            File(files, "linux/data/sessions/chat/state.sqlite").apply { parentFile!!.mkdirs(); writeText("not a database") }
            assertThrows(SQLiteException::class.java) {
                createBackupArchive(files, File(directory, "backup.zip"), ProjectsState())
            }
            assertFalse(directory.listFiles()!!.any { it.name.startsWith("database-") })
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun invalidUploadConnectionsFailBeforeCreatingAnArchive() {
        val directory = directory()
        val app = object : Application() {
            override fun getFilesDir(): File = error("Storage must not be accessed")
            override fun getCacheDir() = directory
        }
        try {
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { SessionBackup(app).upload(BackupConnection(), ProjectsState()) }
            }
            assertTrue(directory.listFiles()!!.isEmpty())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun failedTransportRemovesTheArchiveWithoutChangingConversationFiles() = runBlocking {
        val directory = directory()
        val files = File(directory, "files").apply { mkdirs() }
        val cache = File(directory, "cache").apply { mkdirs() }
        val noBackup = File(directory, "no-backup").apply { mkdirs() }
        val app = object : Application() {
            override fun getFilesDir() = files
            override fun getCacheDir() = cache
            override fun getNoBackupFilesDir() = noBackup
        }
        try {
            val marker = File(files, "linux/data/workspace/keep.txt").apply { parentFile!!.mkdirs(); writeText("keep") }
            val port = ServerSocket(0).use { it.localPort }
            val failure = runCatching {
                SessionBackup(app).upload(BackupConnection("127.0.0.1", port.toString(), "user", "password", "/"), ProjectsState())
            }.exceptionOrNull()
            assertTrue(failure.toString(), failure is JSchException)
            assertTrue(generateSequence(failure) { it.cause }.any { it is ConnectException })
            assertEquals("keep", marker.readText())
            assertTrue(cache.listFiles()!!.isEmpty())
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun directory() = File(
        InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
        "backup-failure-${UUID.randomUUID()}",
    ).apply { mkdirs() }
}
