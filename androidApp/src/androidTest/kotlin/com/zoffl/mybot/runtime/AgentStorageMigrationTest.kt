package com.zoffl.mybot.runtime

import android.app.Application
import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentStorageMigrationTest {
    private fun directory() = File(
        InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
        "storage-coverage-${UUID.randomUUID()}",
    ).apply { mkdirs() }

    @Test
    fun storageMigratesLegacyFilesAndPreservesLaterChanges() {
        val directory = directory()
        try {
            for (name in listOf("sessions", "projects", "workspace")) {
                File(directory, "linux/rootfs/$name/nested").mkdirs()
                File(directory, "linux/rootfs/$name/nested/keep.txt").writeText(name)
            }
            val storage = AgentEnvironment.Storage(directory)
            storage.prepare { }
            for (name in listOf("sessions", "projects", "workspace")) {
                assertEquals(name, File(storage.root, "$name/nested/keep.txt").readText())
                assertFalse(File(directory, "linux/rootfs/$name").exists())
            }
            assertTrue(storage.home.isDirectory)
            assertTrue(storage.temporary.isDirectory)
            File(storage.workspace, "new.txt").writeText("new")
            storage.prepare { }
            assertEquals("new", File(storage.workspace, "new.txt").readText())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun storageRejectsConflictingMigrationWithoutOverwritingEitherCopy() {
        val directory = directory()
        try {
            val previous = File(directory, "linux/rootfs/sessions/keep.txt")
            previous.parentFile!!.mkdirs()
            previous.writeText("previous")
            val current = File(directory, "linux/data/sessions/keep.txt")
            current.parentFile!!.mkdirs()
            current.writeText("current")
            assertThrows(IllegalStateException::class.java) {
                AgentEnvironment.Storage(directory).prepare { error("must not run") }
            }
            assertEquals("previous", previous.readText())
            assertEquals("current", current.readText())
            assertFalse(File(directory, "linux/data/.migrated").exists())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun storageReleasesItsLockWhenTheCallerFails() {
        val directory = directory()
        try {
            val storage = AgentEnvironment.Storage(directory)
            assertThrows(IllegalArgumentException::class.java) {
                storage.prepare { throw IllegalArgumentException("caller failed") }
            }
            storage.prepare { File(storage.workspace, "notes.txt").writeText("Saved after retry") }
            assertEquals("Saved after retry", File(storage.workspace, "notes.txt").readText())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun identityPersistsAndExplicitResetCreatesANewIdentity() {
        val directory = directory()
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val preferences = base.getSharedPreferences("identity-${UUID.randomUUID()}", Context.MODE_PRIVATE)
        val app = object : Application() {
            override fun getFilesDir() = directory
            override fun getNoBackupFilesDir() = File(directory, "no-backup").apply { mkdirs() }
            override fun getSharedPreferences(name: String, mode: Int) = preferences
        }
        try {
            val first = agentEnvironment(app).defaultSessionId()
            assertEquals(first, UUID.fromString(first).toString())
            assertEquals(first, agentEnvironment(app).defaultSessionId())
            val next = agentEnvironment(app).newDefaultSessionId()
            assertNotEquals(first, next)
            assertEquals(next, agentEnvironment(app).defaultSessionId())
            preferences.edit().clear().commit()
            val previous = UUID.randomUUID().toString()
            File(app.noBackupFilesDir, "embedded-linux.json").writeText("""{"sessionId":"$previous"}""")
            assertEquals(previous, agentEnvironment(app).defaultSessionId())
            preferences.edit().clear().commit()
            File(app.noBackupFilesDir, "embedded-linux.json").writeText("""{"sessionId":"invalid"}""")
            assertThrows(IllegalArgumentException::class.java) { agentEnvironment(app).defaultSessionId() }
        } finally {
            preferences.edit().clear().commit()
            directory.deleteRecursively()
        }
    }
}
