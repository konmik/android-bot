package com.zoffl.mybot.settings

import android.util.AtomicFile

import kotlinx.coroutines.Dispatchers

import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.result.assertFailure
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import com.zoffl.mybot.gateway.settings.BackupConnection
import com.zoffl.mybot.gateway.settings.BackupSettings

class BackupConnectionPersistenceTest {
    @get:Rule
    val temporary = TemporaryFolder(InstrumentationRegistry.getInstrumentation().targetContext.noBackupFilesDir)

    private val saved = BackupConnection("backup.example.com", "22", "user", " secret ", "/archives")

    @Test
    fun savingTrimsConnectionFieldsButPreservesThePasswordExactly() = runBlocking {
        BackupSettings(AtomicFile(File(temporary.root, "backup-connection.json")), ioDispatcher = Dispatchers.IO).save(BackupConnection(" backup.example.com ", " 22 ", " user ", " secret ", " /archives ")).assertSuccess()

        assertEquals(saved, BackupSettings(AtomicFile(File(temporary.root, "backup-connection.json")), ioDispatcher = Dispatchers.IO).load().assertSuccess())
    }

    @Test
    fun invalidConnectionChangesNeverReplaceTheSavedDestination() = runBlocking {
        val settings = BackupSettings(AtomicFile(File(temporary.root, "backup-connection.json")), ioDispatcher = Dispatchers.IO)
        settings.save(saved).assertSuccess()
        for (invalid in listOf(
            saved.copy(host = "bad host"), saved.copy(host = "bad/host"), saved.copy(host = "bad\u0000host"),
            saved.copy(username = "user\u0000name"), saved.copy(folder = "/bad\u0000folder"), saved.copy(password = " \n"),
        )) {
            settings.save(invalid).assertFailure()

            assertEquals(saved, BackupSettings(AtomicFile(File(temporary.root, "backup-connection.json")), ioDispatcher = Dispatchers.IO).load().assertSuccess())
        }
    }

    @Test
    fun invalidPersistedConnectionsAreReportedWithoutRewritingTheFile() = runBlocking {
        val file = File(temporary.root, "backup-connection.json")
        val content = """{"host":"backup.example.com","port":"0","username":"user","password":"secret","folder":"/"}"""
        file.writeText(content)

        BackupSettings(AtomicFile(File(temporary.root, "backup-connection.json")), ioDispatcher = Dispatchers.IO).load().assertFailure()

        assertEquals(content, file.readText())
    }

    @Test
    fun interruptedSavesPreserveTheDestinationAndAllowANewSave() = runBlocking {
        val directory = temporary.root
        val settings = BackupSettings(AtomicFile(File(directory, "backup-connection.json")), ioDispatcher = Dispatchers.IO)
        settings.save(saved).assertSuccess()
        val file = File(directory, "backup-connection.json")
        val committed = file.readText()
        val storage = FailingSettingsWrite(file)
        val replacement = saved.copy(host = "replacement.example.com")

        BackupSettings(storage.atomicFile, ioDispatcher = Dispatchers.IO).save(replacement).assertFailure()

        assertTrue("The failure must happen after writing starts", storage.wrotePartialData)
        assertEquals(committed, file.readText())
        assertFalse(Files.exists(File(directory, "backup-connection.json.new").toPath(), LinkOption.NOFOLLOW_LINKS))
        assertEquals(saved, BackupSettings(AtomicFile(File(directory, "backup-connection.json")), ioDispatcher = Dispatchers.IO).load().assertSuccess())
        settings.save(replacement).assertSuccess()
        assertEquals(replacement, BackupSettings(AtomicFile(File(directory, "backup-connection.json")), ioDispatcher = Dispatchers.IO).load().assertSuccess())
    }
}
