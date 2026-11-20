package com.zoffl.mybot.settings

import android.util.AtomicFile

import kotlinx.coroutines.Dispatchers

import com.zoffl.mybot.util.Result
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.result.assertFailure

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import com.zoffl.mybot.gateway.settings.BackupConnection
import com.zoffl.mybot.gateway.settings.BackupSettings

class BackupSettingsTest {
    @Test
    fun savesAcrossOwnersAndRejectsInvalidChanges() = runBlocking {
        val directory = File(InstrumentationRegistry.getInstrumentation().targetContext.noBackupFilesDir, "backup-test-${System.nanoTime()}")
        try {
            val settings = BackupSettings(AtomicFile(File(directory, "backup-connection.json")), ioDispatcher = Dispatchers.IO)
            assertEquals(BackupConnection(), settings.load().assertSuccess())
            assertEquals(BackupConnection(), settings.state.value.connection)
            assertEquals("22", settings.load().assertSuccess().port)
            val connection = BackupConnection("backup.example.com", "2022", "test-user", " test-password ", "/backups")
            settings.save(connection).assertSuccess()
            assertEquals(connection, settings.state.value.connection)
            assertEquals(connection, BackupSettings(AtomicFile(File(directory, "backup-connection.json")), ioDispatcher = Dispatchers.IO).load().assertSuccess())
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
                assertEquals(connection, settings.state.value.connection)
                assertEquals(connection, BackupSettings(AtomicFile(File(directory, "backup-connection.json")), ioDispatcher = Dispatchers.IO).load().assertSuccess())
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun malformedSettingsAreReported(): Unit = runBlocking {
        val directory = File(InstrumentationRegistry.getInstrumentation().targetContext.noBackupFilesDir, "backup-test-${System.nanoTime()}")
        try {
            directory.mkdirs()
            File(directory, "backup-connection.json").writeText("malformed")
            val settings = BackupSettings(AtomicFile(File(directory, "backup-connection.json")), ioDispatcher = Dispatchers.IO)
            assertEquals(settings.load().assertFailure(), settings.state.value.error)
        } finally {
            directory.deleteRecursively()
        }
    }
}
