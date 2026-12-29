package com.zoffl.android.bot.runtime

import com.zoffl.android.bot.fixtures.mockDispatchers
import io.mockk.every
import io.mockk.mockk
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.result.assertFailure
import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.gateway.projects.ProjectStore
import com.zoffl.android.bot.gateway.runtime.AgentStorage

class AgentEnvironmentFailureTest {
    @Test
    fun invalidConversationIdsDoNotCreateStorageOrStartTheRuntime() {
        val directory = directory()
        val app = mockk<Application>().apply {
            every { filesDir } answers { directory }
        }
        try {
            for (id in listOf("invalid", "1-1-1-1-1", "A0000000-0000-0000-0000-000000000000")) {
                runBlocking { agentEnvironment(app).openSession(id, "/workspace", "owner", DisplayPolicy.VirtualOnly) }.assertFailure()
            }
            assertFalse(File(directory, "linux").exists())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun storageFailurePreservesBlockingFilesAndDoesNotRunTheAction() = runBlocking {
        for (path in listOf("linux/data", "linux/data/sessions", "linux/data/projects", "linux/data/workspace", "linux/data/home", "linux/data/tmp")) {
            val directory = directory()
            try {
                val blocker = File(directory, path)
                blocker.parentFile!!.mkdirs()
                blocker.writeText("keep")
                AgentStorage(mockk<Context> { every { filesDir } returns directory }, mockDispatchers(Dispatchers.IO)).prepare().assertFailure()
                assertEquals("keep", blocker.readText())
                blocker.delete()
                AgentStorage(mockk<Context> { every { filesDir } returns directory }, mockDispatchers(Dispatchers.IO)).prepare().assertSuccess()
            } finally {
                directory.deleteRecursively()
            }
        }
    }

    @Test
    fun identityWriteFailuresAreReportedForNewIdentities() = runBlocking {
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
            ProjectStore(app, AgentStorage(app, mockDispatchers(Dispatchers.IO)), mockDispatchers(Dispatchers.IO)).ensureSessionIdForCwd("/workspace").assertFailure()
            assertFalse(preferences.contains("session-id"))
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
