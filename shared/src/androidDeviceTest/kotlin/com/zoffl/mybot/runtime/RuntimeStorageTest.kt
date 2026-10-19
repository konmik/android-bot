package com.zoffl.mybot.runtime

import android.system.Os
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RuntimeStorageTest {
    @Test
    fun preservesExistingSessionsAndCredentialsAcrossRepeatedInitialization() {
        val directory = testDirectory()
        try {
            File(directory, "pi-sessions/history.jsonl").apply { parentFile!!.mkdirs(); writeText("conversation history") }
            File(directory, "pi-agent/auth.json").apply { parentFile!!.mkdirs(); writeText("saved credentials") }
            File(directory, "pi-agent/auth.json.bak").writeText("saved credential backup")
            val first = RuntimeStorage(directory)
            val second = RuntimeStorage(directory)
            assertEquals(first.sessionsDirectory, second.sessionsDirectory)
            assertEquals("conversation history", File(second.sessionsDirectory, "history.jsonl").readText())
            assertEquals("saved credentials", File(second.agentDirectory, "auth.json").readText())
            assertEquals("saved credential backup", File(second.agentDirectory, "auth.json.bak").readText())
            assertFalse(File(directory, "pi-sessions").exists())
            assertFalse(File(directory, "pi-agent").exists())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun conflictsPreserveEverySourceBeforeAnyMigrationStarts() {
        val directory = testDirectory()
        try {
            val history = File(directory, "pi-sessions/history.jsonl").apply { parentFile!!.mkdirs(); writeText("history") }
            val oldAuth = File(directory, "pi-agent/auth.json").apply { parentFile!!.mkdirs(); writeText("original") }
            val newAuth = File(directory, "agent/auth.json").apply { parentFile!!.mkdirs(); writeText("existing") }
            assertTrue(runCatching { RuntimeStorage(directory) }.isFailure)
            assertEquals("history", history.readText())
            assertEquals("original", oldAuth.readText())
            assertEquals("existing", newAuth.readText())
            assertFalse(File(directory, "sessions").exists())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun symbolicLinksCannotRedirectTheMigration() {
        val directory = testDirectory()
        try {
            val outside = File(directory, "outside").apply { mkdirs() }
            val secret = File(outside, "secret").apply { writeText("private") }
            val link = File(directory, "pi-sessions")
            Os.symlink(outside.absolutePath, link.absolutePath)
            assertTrue(runCatching { RuntimeStorage(directory) }.isFailure)
            assertEquals("private", secret.readText())
            assertTrue(link.delete())
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun testDirectory() = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
        "storage-test-${System.nanoTime()}").apply { mkdirs() }
}
