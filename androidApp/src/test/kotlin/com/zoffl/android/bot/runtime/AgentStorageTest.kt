package com.zoffl.android.bot.runtime

import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.zoffl.android.bot.fixtures.mockDispatchers
import io.mockk.every
import io.mockk.mockk
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.result.assertFailure
import android.app.Application
import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import com.zoffl.android.bot.gateway.projects.ProjectStore
import com.zoffl.android.bot.gateway.runtime.AgentStorage

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AgentStorageTest {
    private fun directory() = File(
        InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
        "storage-coverage-${UUID.randomUUID()}",
    ).apply { mkdirs() }

    @Test
    fun storageReleasesItsLockWhenTheCallerFails() = runBlocking {
        val directory = directory()
        try {
            val storage = AgentStorage(mockk<Context> { every { filesDir } returns directory }, mockDispatchers(Dispatchers.IO))
            val blocker = File(directory, "linux").apply { writeText("block") }
            storage.prepare().assertFailure()
            blocker.delete()
            storage.prepare().assertSuccess()
            File(storage.workspaceDirectory(), "notes.txt").writeText("Saved after retry")
            assertEquals("Saved after retry", File(storage.workspaceDirectory(), "notes.txt").readText())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun identityPersists() = runBlocking {
        val directory = directory()
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val preferences = base.getSharedPreferences("identity-${UUID.randomUUID()}", Context.MODE_PRIVATE)
        val app = mockk<Application>().apply {
            every { filesDir } answers { directory }
            every { noBackupFilesDir } answers { File(directory, "no-backup").apply { mkdirs() } }
            every { getSharedPreferences(any(), any()) } answers { val name = arg<String>(0); val mode = arg<Int>(1); preferences }
            every { getString(any()) } answers { base.getString(firstArg()) }
        }
        try {
            val store = ProjectStore(app, AgentStorage(app, mockDispatchers(Dispatchers.IO)), mockDispatchers(Dispatchers.IO))
            val first = store.ensureSessionIdForCwd("/workspace").assertSuccess()
            assertEquals(first, UUID.fromString(first).toString())
            assertEquals(first, ProjectStore(app, AgentStorage(app, mockDispatchers(Dispatchers.IO)), mockDispatchers(Dispatchers.IO)).ensureSessionIdForCwd("/workspace").assertSuccess())
        } finally {
            preferences.edit().clear().commit()
            directory.deleteRecursively()
        }
    }
}
