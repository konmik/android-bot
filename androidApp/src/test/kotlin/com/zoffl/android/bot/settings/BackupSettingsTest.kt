package com.zoffl.android.bot.settings

import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.zoffl.android.bot.fixtures.mockDispatchers
import android.app.Application
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.android.bot.gateway.settings.BackupConnection
import com.zoffl.android.bot.gateway.settings.BackupSettingsStore
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.settings.BackupSettings
import com.zoffl.android.bot.stateful.settings.BackupSettingsState
import com.zoffl.android.bot.stateful.settings.backupConnectionOf
import io.mockk.every
import io.mockk.mockk
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BackupSettingsTest {
    private fun mockApp(directory: File) = mockk<Application> {
        every { noBackupFilesDir } returns directory
        every { getString(any()) } answers { InstrumentationRegistry.getInstrumentation().targetContext.getString(firstArg()) }
    }

    @Test
    fun savesAcrossOwnersAndRejectsInvalidChanges() = runBlocking {
        val directory = File(InstrumentationRegistry.getInstrumentation().targetContext.noBackupFilesDir, "backup-test-${System.nanoTime()}")
        val app = mockApp(directory)
        try {
            val settings = BackupSettings(BackupSettingsStore(app, mockDispatchers(Dispatchers.IO)), mockDispatchers())
            assertEquals(BackupConnection(), settings.load().assertSuccess())
            assertEquals(BackupConnection(), backupConnectionOf(settings.state.value))
            assertEquals("22", settings.load().assertSuccess().port)
            val connection = BackupConnection("backup.example.com", "2022", "test-user", " test-password ", "/backups")
            settings.save(connection).assertSuccess()
            assertEquals(connection, backupConnectionOf(settings.state.value))
            assertEquals(connection, BackupSettings(BackupSettingsStore(app, mockDispatchers(Dispatchers.IO)), mockDispatchers()).load().assertSuccess())
            for (invalid in listOf(
                connection.copy(host = ""),
                connection.copy(port = "0"),
                connection.copy(port = "65536"),
                connection.copy(port = "invalid"),
                connection.copy(username = ""),
                connection.copy(password = ""),
                connection.copy(folder = "relative"),
            )) {
                settings.save(invalid).assertFailure()
                assertEquals(connection, backupConnectionOf(settings.state.value))
                assertEquals(connection, BackupSettings(BackupSettingsStore(app, mockDispatchers(Dispatchers.IO)), mockDispatchers()).load().assertSuccess())
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun malformedSettingsAreReported(): Unit = runBlocking {
        val directory = File(InstrumentationRegistry.getInstrumentation().targetContext.noBackupFilesDir, "backup-test-${System.nanoTime()}")
        val app = mockApp(directory)
        try {
            directory.mkdirs()
            File(directory, "backup-connection.json").writeText("malformed")
            val settings = BackupSettings(BackupSettingsStore(app, mockDispatchers(Dispatchers.IO)), mockDispatchers())
            assertEquals(settings.load().assertFailure(), (settings.state.value as BackupSettingsState.Failed).error)
        } finally {
            directory.deleteRecursively()
        }
    }
}
