package com.zoffl.mybot.settings

import kotlinx.coroutines.Dispatchers

import com.zoffl.mybot.result.Result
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
            val settings = BackupSettings(directory, ioDispatcher = Dispatchers.IO)
            assertEquals(BackupConnection(), settings.load().assertSuccess())
            assertEquals("22", settings.load().assertSuccess().port)
            val connection = BackupConnection("backup.example.com", "2022", "test-user", " test-password ", "/backups")
            settings.save(connection).assertSuccess()
            assertEquals(connection, BackupSettings(directory, ioDispatcher = Dispatchers.IO).load().assertSuccess())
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
                assertEquals(connection, BackupSettings(directory, ioDispatcher = Dispatchers.IO).load().assertSuccess())
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun legacyProtocolsLoadWithoutChangingConnectionDetails() = runBlocking {
        val directory = File(InstrumentationRegistry.getInstrumentation().targetContext.noBackupFilesDir, "backup-test-${System.nanoTime()}")
        try {
            directory.mkdirs()
            val file = File(directory, "backup-connection.json")
            for (protocol in listOf("FTP", "SFTP")) {
                for (port in listOf("21", "22", "2022")) {
                    file.writeText("""{"host":"backup.example.com","port":"$port","username":"test-user","password":" test-password ","folder":"/backups","protocol":"$protocol"}""")
                    val connection = BackupConnection("backup.example.com", port, "test-user", " test-password ", "/backups")
                    assertEquals(connection, BackupSettings(directory, ioDispatcher = Dispatchers.IO).load().assertSuccess())
                    BackupSettings(directory, ioDispatcher = Dispatchers.IO).save(connection).assertSuccess()
                    assertEquals(connection, BackupSettings(directory, ioDispatcher = Dispatchers.IO).load().assertSuccess())
                }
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
            BackupSettings(directory, ioDispatcher = Dispatchers.IO).load().assertFailure()
        } finally {
            directory.deleteRecursively()
        }
    }
}
