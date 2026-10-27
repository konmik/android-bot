package com.zoffl.mybot.runtime

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.system.Os
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

class AgentEnvironmentFailureTest {
    @Test
    fun invalidConversationIdsDoNotCreateStorageOrStartTheRuntime() {
        val directory = directory()
        val app = object : Application() {
            override fun getFilesDir() = directory
        }
        try {
            for (id in listOf("invalid", "1-1-1-1-1", "A0000000-0000-0000-0000-000000000000")) {
                assertThrows(IllegalArgumentException::class.java) {
                    runBlocking { agentEnvironment(app).open(null, id, "owner") }
                }
            }
            assertFalse(File(directory, "linux").exists())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun storageFailurePreservesBlockingFilesAndDoesNotRunTheAction() {
        for (path in listOf("linux/data", "linux/data/sessions", "linux/data/projects", "linux/data/workspace", "linux/data/home", "linux/data/tmp")) {
            val directory = directory()
            try {
                val blocker = File(directory, path)
                blocker.parentFile!!.mkdirs()
                blocker.writeText("keep")
                var called = false
                assertThrows(IllegalStateException::class.java) {
                    AgentEnvironment.Storage(directory).prepare { called = true }
                }
                assertFalse(called)
                assertEquals("keep", blocker.readText())
                blocker.delete()
                assertEquals("recovered", AgentEnvironment.Storage(directory).prepare { "recovered" })
            } finally {
                directory.deleteRecursively()
            }
        }
    }

    @Test
    fun identityWriteFailuresAreReportedForNewAndResetIdentities() {
        val directory = directory()
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val preferences = base.getSharedPreferences("failed-identity-${UUID.randomUUID()}", Context.MODE_PRIVATE)
        val rejected = object : SharedPreferences by preferences {
            override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor by preferences.edit() {
                override fun putString(key: String?, value: String?): SharedPreferences.Editor = this
                override fun commit() = false
            }
        }
        val app = object : Application() {
            override fun getFilesDir() = directory
            override fun getNoBackupFilesDir() = directory
            override fun getSharedPreferences(name: String, mode: Int) = rejected
        }
        try {
            assertThrows(IllegalStateException::class.java) { agentEnvironment(app).defaultSessionId() }
            assertThrows(IllegalStateException::class.java) { agentEnvironment(app).newDefaultSessionId() }
            assertFalse(preferences.contains("session-id"))
        } finally {
            preferences.edit().clear().commit()
            directory.deleteRecursively()
        }
    }

    @Test
    fun migrationFailurePreservesLegacyDataAndCanBeRetried() {
        val directory = directory()
        val legacy = File(directory, "linux/rootfs").apply { mkdirs() }
        try {
            val previous = File(legacy, "sessions/keep.txt").apply { parentFile!!.mkdirs(); writeText("conversation") }
            Os.chmod(legacy.absolutePath, 365)
            assertThrows(IllegalStateException::class.java) {
                AgentEnvironment.Storage(directory).prepare { error("Must not run") }
            }
            assertEquals("conversation", previous.readText())
            assertFalse(File(directory, "linux/data/.migrated").exists())
            Os.chmod(legacy.absolutePath, 493)
            val storage = AgentEnvironment.Storage(directory)
            storage.prepare { }
            assertEquals("conversation", File(storage.sessions, "keep.txt").readText())
            assertFalse(previous.exists())
        } finally {
            Os.chmod(legacy.absolutePath, 493)
            directory.deleteRecursively()
        }
    }

    @Test
    fun previousNoncanonicalIdentitiesFailWithoutSavingAReplacement() {
        val directory = directory()
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val preferences = base.getSharedPreferences("previous-identity-${UUID.randomUUID()}", Context.MODE_PRIVATE)
        val app = object : Application() {
            override fun getFilesDir() = directory
            override fun getNoBackupFilesDir() = directory
            override fun getSharedPreferences(name: String, mode: Int) = preferences
        }
        try {
            for (id in listOf("1-1-1-1-1", "A0000000-0000-0000-0000-000000000000")) {
                File(directory, "embedded-linux.json").writeText("""{"sessionId":"$id"}""")
                assertThrows(IllegalArgumentException::class.java) { agentEnvironment(app).defaultSessionId() }
                assertFalse(preferences.contains("session-id"))
            }
        } finally {
            preferences.edit().clear().commit()
            directory.deleteRecursively()
        }
    }

    private fun directory() = File(
        InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
        "environment-failure-${UUID.randomUUID()}",
    ).apply { mkdirs() }
}
