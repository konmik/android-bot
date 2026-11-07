package com.zoffl.mybot.runtime

import io.mockk.every
import io.mockk.mockk
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.assertSuccess
import com.zoffl.mybot.util.assertFailure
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
import org.junit.Test
import com.zoffl.mybot.gateway.runtime.AgentStorage
import com.zoffl.mybot.gateway.runtime.ChatIdentityStore

class AgentEnvironmentFailureTest {
    @Test
    fun invalidConversationIdsDoNotCreateStorageOrStartTheRuntime() {
        val directory = directory()
        val app = mockk<Application>().apply {
            every { filesDir } answers { directory }
        }
        try {
            for (id in listOf("invalid", "1-1-1-1-1", "A0000000-0000-0000-0000-000000000000")) {
                runBlocking { agentEnvironment(app).open(id, "/workspace", "owner") }.assertFailure()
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
                AgentStorage(mockk<Context> { every { filesDir } returns directory }).prepare { called = true; Result.Success(Unit) }.assertFailure()
                assertFalse(called)
                assertEquals("keep", blocker.readText())
                blocker.delete()
                assertEquals("recovered", AgentStorage(mockk<Context> { every { filesDir } returns directory }).prepare { Result.Success("recovered") }.assertSuccess())
            } finally {
                directory.deleteRecursively()
            }
        }
    }

    @Test
    fun identityWriteFailuresAreReportedForNewIdentities() {
        val directory = directory()
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val preferences = base.getSharedPreferences("failed-identity-${UUID.randomUUID()}", Context.MODE_PRIVATE)
        val rejectedEditor = mockk<SharedPreferences.Editor>().apply {
            every { putString(any(), any()) } returns this
            every { commit() } returns false
        }
        val rejected = mockk<SharedPreferences>().apply {
            every { getString(any(), any()) } answers { preferences.getString(firstArg(), secondArg()) }
            every { edit() } returns rejectedEditor
        }
        val app = mockk<Application>().apply {
            every { filesDir } answers { directory }
            every { noBackupFilesDir } answers { directory }
            every { getSharedPreferences(any(), any()) } answers { val name = arg<String>(0); val mode = arg<Int>(1); rejected }
        }
        try {
            ChatIdentityStore(app).current().assertFailure()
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
            AgentStorage(mockk<Context> { every { filesDir } returns directory }).prepare<Unit> { error("Must not run") }.assertFailure()
            assertEquals("conversation", previous.readText())
            assertFalse(File(directory, "linux/data/.migrated").exists())
            Os.chmod(legacy.absolutePath, 493)
            val storage = AgentStorage(mockk<Context> { every { filesDir } returns directory })
            storage.prepare { Result.Success(Unit) }.assertSuccess()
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
        val app = mockk<Application>().apply {
            every { filesDir } answers { directory }
            every { noBackupFilesDir } answers { directory }
            every { getSharedPreferences(any(), any()) } answers { val name = arg<String>(0); val mode = arg<Int>(1); preferences }
        }
        try {
            for (id in listOf("1-1-1-1-1", "A0000000-0000-0000-0000-000000000000")) {
                File(directory, "embedded-linux.json").writeText("""{"sessionId":"$id"}""")
                ChatIdentityStore(app).current().assertFailure()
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
