package com.zoffl.mybot.settings

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupSettingsTest {
    @Test
    fun savesAcrossOwnersAndRejectsInvalidChanges() = runBlocking {
        val directory = File(InstrumentationRegistry.getInstrumentation().targetContext.noBackupFilesDir, "backup-test-${System.nanoTime()}")
        try {
            val settings = BackupSettings(directory)
            assertEquals(BackupConnection(), settings.load())
            val connection = BackupConnection("backup.example.com", "2022", "test-user", " test-password ", "/backups", BackupProtocol.SFTP)
            settings.save(connection)
            assertEquals(connection, BackupSettings(directory).load())
            for (invalid in listOf(
                connection.copy(host = ""),
                connection.copy(port = "0"),
                connection.copy(port = "65536"),
                connection.copy(port = "invalid"),
                connection.copy(username = ""),
                connection.copy(password = ""),
                connection.copy(folder = "relative"),
            )) {
                assertTrue(runCatching { settings.save(invalid) }.isFailure)
                assertEquals(connection, BackupSettings(directory).load())
            }
            settings.save(connection.copy(protocol = BackupProtocol.FTP, port = "21"))
            assertEquals(BackupProtocol.FTP, BackupSettings(directory).load().protocol)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun malformedSettingsAreReported() = runBlocking {
        val directory = File(InstrumentationRegistry.getInstrumentation().targetContext.noBackupFilesDir, "backup-test-${System.nanoTime()}")
        try {
            directory.mkdirs()
            File(directory, "backup-connection.json").writeText("malformed")
            assertTrue(runCatching { BackupSettings(directory).load() }.isFailure)
        } finally {
            directory.deleteRecursively()
        }
    }
}
