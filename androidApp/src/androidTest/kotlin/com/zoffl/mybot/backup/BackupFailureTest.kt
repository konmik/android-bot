package com.zoffl.mybot.backup

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers

import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.result.assertFailure
import android.app.Application
import android.system.Os
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.mybot.stateful.projects.ProjectsState
import com.zoffl.mybot.gateway.settings.BackupConnection
import java.io.File
import java.net.ServerSocket
import java.util.UUID
import java.util.zip.ZipFile
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import com.zoffl.mybot.gateway.backup.SessionBackup
import com.zoffl.mybot.gateway.backup.createBackupArchive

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
            createBackupArchive(files, output, ProjectsState()).assertSuccess()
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
            createBackupArchive(files, File(directory, "backup.zip"), ProjectsState()).assertFailure()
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
                createBackupArchive(files, File(directory, "backup.zip"), ProjectsState()).assertFailure()
                assertEquals("keep", source.readText())
                assertTrue(linked.delete())
            } finally {
                directory.deleteRecursively()
            }
        }
    }

    @Test
    fun anUncheckpointedSessionDatabaseFailsWithoutChangingItsFiles() {
        val directory = directory()
        try {
            val files = File(directory, "files").apply { mkdirs() }
            val database = File(files, "linux/data/sessions/chat/state.sqlite").apply { parentFile!!.mkdirs(); writeText("database") }
            val journal = File(database.path + "-wal").apply { writeText("pending data") }
            val failure = createBackupArchive(files, File(directory, "backup.zip"), ProjectsState()).assertFailure()
            assertEquals("A conversation database has pending journal files.", failure)
            assertEquals("database", database.readText())
            assertEquals("pending data", journal.readText())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun invalidUploadConnectionsFailBeforeCreatingAnArchive() {
        val directory = directory()
        val app = mockk<Application>().apply {
            every { filesDir } answers { error("Storage must not be accessed") }
            every { cacheDir } answers { directory }
        }
        try {
            runBlocking { SessionBackup(app, ioDispatcher = Dispatchers.IO).upload(BackupConnection(), ProjectsState()).assertFailure() }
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
        val app = mockk<Application>().apply {
            every { filesDir } answers { files }
            every { cacheDir } answers { cache }
            every { noBackupFilesDir } answers { noBackup }
        }
        try {
            val marker = File(files, "linux/data/workspace/keep.txt").apply { parentFile!!.mkdirs(); writeText("keep") }
            val port = ServerSocket(0).use { it.localPort }
            val failure = SessionBackup(app, ioDispatcher = Dispatchers.IO).upload(BackupConnection("127.0.0.1", port.toString(), "user", "password", "/"), ProjectsState()).assertFailure()
            assertEquals("Could not upload the backup.", failure)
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
