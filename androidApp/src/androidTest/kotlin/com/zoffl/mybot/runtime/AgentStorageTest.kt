package com.zoffl.mybot.runtime

import io.mockk.every
import io.mockk.mockk
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.result.assertFailure
import android.app.Application
import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Test
import com.zoffl.mybot.gateway.projects.ProjectStore
import com.zoffl.mybot.gateway.runtime.AgentStorage

class AgentStorageTest {
    private fun directory() = File(
        InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
        "storage-coverage-${UUID.randomUUID()}",
    ).apply { mkdirs() }

    @Test
    fun storageReleasesItsLockWhenTheCallerFails() {
        val directory = directory()
        try {
            val storage = AgentStorage(mockk<Context> { every { filesDir } returns directory })
            storage.prepare { Result.Failure("caller failed") }.assertFailure()
            storage.prepare { File(storage.workspace, "notes.txt").writeText("Saved after retry"); Result.Success(Unit) }.assertSuccess()
            assertEquals("Saved after retry", File(storage.workspace, "notes.txt").readText())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun identityPersists() {
        val directory = directory()
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val preferences = base.getSharedPreferences("identity-${UUID.randomUUID()}", Context.MODE_PRIVATE)
        val app = mockk<Application>().apply {
            every { filesDir } answers { directory }
            every { noBackupFilesDir } answers { File(directory, "no-backup").apply { mkdirs() } }
            every { getSharedPreferences(any(), any()) } answers { val name = arg<String>(0); val mode = arg<Int>(1); preferences }
        }
        try {
            val store = ProjectStore(app, AgentStorage(app))
            val first = store.ensureChatSessionId().assertSuccess()
            assertEquals(first, UUID.fromString(first).toString())
            assertEquals(first, ProjectStore(app, AgentStorage(app)).ensureChatSessionId().assertSuccess())
        } finally {
            preferences.edit().clear().commit()
            directory.deleteRecursively()
        }
    }
}
