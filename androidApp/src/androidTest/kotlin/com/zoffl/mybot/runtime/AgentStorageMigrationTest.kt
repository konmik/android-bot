package com.zoffl.mybot.runtime

import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.result.assertFailure
import android.app.Application
import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import com.zoffl.mybot.gateway.runtime.AgentStorage
import com.zoffl.mybot.gateway.runtime.ChatIdentityStore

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
            val storage = AgentStorage(directory)
            storage.prepare { Result.Success(Unit) }.assertSuccess()
            for (name in listOf("sessions", "projects", "workspace")) {
                assertEquals(name, File(storage.root, "$name/nested/keep.txt").readText())
                assertFalse(File(directory, "linux/rootfs/$name").exists())
            }
            assertTrue(storage.home.isDirectory)
            assertTrue(storage.temporary.isDirectory)
            File(storage.workspace, "new.txt").writeText("new")
            storage.prepare { Result.Success(Unit) }.assertSuccess()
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
            AgentStorage(directory).prepare<Unit> { error("must not run") }.assertFailure()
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
            val storage = AgentStorage(directory)
            storage.prepare { Result.Failure("caller failed") }.assertFailure()
            storage.prepare { File(storage.workspace, "notes.txt").writeText("Saved after retry"); Result.Success(Unit) }.assertSuccess()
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
            val first = ChatIdentityStore(app).current().assertSuccess()
            assertEquals(first, UUID.fromString(first).toString())
            assertEquals(first, ChatIdentityStore(app).current().assertSuccess())
            val next = ChatIdentityStore(app).replace().assertSuccess()
            assertNotEquals(first, next)
            assertEquals(next, ChatIdentityStore(app).current().assertSuccess())
            preferences.edit().clear().commit()
            val previous = UUID.randomUUID().toString()
            File(app.noBackupFilesDir, "embedded-linux.json").writeText("""{"sessionId":"$previous"}""")
            assertEquals(previous, ChatIdentityStore(app).current().assertSuccess())
            preferences.edit().clear().commit()
            File(app.noBackupFilesDir, "embedded-linux.json").writeText("""{"sessionId":"invalid"}""")
            ChatIdentityStore(app).current().assertFailure()
        } finally {
            preferences.edit().clear().commit()
            directory.deleteRecursively()
        }
    }
}
