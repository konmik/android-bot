package com.zoffl.mybot.settings

import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BackupConnectionPersistenceTest {
    @get:Rule
    val temporary = TemporaryFolder(InstrumentationRegistry.getInstrumentation().targetContext.noBackupFilesDir)

    private val saved = BackupConnection("backup.example.com", "22", "user", " secret ", "/archives")

    @Test
    fun savingTrimsConnectionFieldsButPreservesThePasswordExactly() = runBlocking {
        BackupSettings(temporary.root).save(BackupConnection(" backup.example.com ", " 22 ", " user ", " secret ", " /archives "))

        assertEquals(saved, BackupSettings(temporary.root).load())
    }

    @Test
    fun invalidConnectionChangesNeverReplaceTheSavedDestination() = runBlocking {
        val settings = BackupSettings(temporary.root)
        settings.save(saved)
        for (invalid in listOf(
            saved.copy(host = "bad host"), saved.copy(host = "bad/host"), saved.copy(host = "bad\u0000host"),
            saved.copy(username = "user\u0000name"), saved.copy(folder = "/bad\u0000folder"), saved.copy(password = " \n"),
        )) {
            assertThrows(IllegalArgumentException::class.java) { runBlocking { settings.save(invalid) } }

            assertEquals(saved, BackupSettings(temporary.root).load())
        }
    }

    @Test
    fun invalidPersistedConnectionsAreReportedWithoutRewritingTheFile() = runBlocking {
        val file = File(temporary.root, "backup-connection.json")
        val content = """{"host":"backup.example.com","port":"0","username":"user","password":"secret","folder":"/"}"""
        file.writeText(content)

        assertThrows(IllegalArgumentException::class.java) { runBlocking { BackupSettings(temporary.root).load() } }

        assertEquals(content, file.readText())
    }

    @Test
    fun interruptedSavesPreserveTheDestinationAndAllowANewSave() = runBlocking {
        val directory = temporary.root
        val settings = BackupSettings(directory)
        settings.save(saved)
        val file = File(directory, "backup-connection.json")
        val committed = file.readText()
        val storage = FailingSettingsWrite(file)
        val replacement = saved.copy(host = "replacement.example.com")

        assertThrows(IOException::class.java) { runBlocking { BackupSettings(storage).save(replacement) } }

        assertTrue("The failure must happen after writing starts", storage.wrotePartialData)
        assertEquals(committed, file.readText())
        assertFalse(Files.exists(File(directory, "backup-connection.json.new").toPath(), LinkOption.NOFOLLOW_LINKS))
        assertEquals(saved, BackupSettings(directory).load())
        settings.save(replacement)
        assertEquals(replacement, BackupSettings(directory).load())
    }
}
