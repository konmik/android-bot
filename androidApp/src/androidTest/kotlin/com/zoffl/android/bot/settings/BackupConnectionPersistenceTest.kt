package com.zoffl.android.bot.settings

import com.zoffl.android.bot.fixtures.mockDispatchers
import android.app.Application
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.android.bot.gateway.settings.BackupConnection
import com.zoffl.android.bot.gateway.settings.BackupSettingsStore
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BackupConnectionPersistenceTest {
    @get:Rule
    val temporary = TemporaryFolder(InstrumentationRegistry.getInstrumentation().targetContext.noBackupFilesDir)

    private val saved = BackupConnection("backup.example.com", "22", "user", " secret ", "/archives")

    private fun app(directory: File = temporary.root) = mockk<Application> {
        every { noBackupFilesDir } returns directory
        every { getString(any()) } answers { InstrumentationRegistry.getInstrumentation().targetContext.getString(firstArg()) }
    }

    @Test
    fun savingTrimsConnectionFieldsButPreservesThePasswordExactly() = runBlocking {
        BackupSettingsStore(app(), mockDispatchers(Dispatchers.IO)).write(BackupConnection(" backup.example.com ", " 22 ", " user ", " secret ", " /archives ")).assertSuccess()

        assertEquals(saved, BackupSettingsStore(app(), mockDispatchers(Dispatchers.IO)).read().assertSuccess())
    }

    @Test
    fun invalidConnectionChangesNeverReplaceTheSavedDestination() = runBlocking {
        val settings = BackupSettingsStore(app(), mockDispatchers(Dispatchers.IO))
        settings.write(saved).assertSuccess()
        for (invalid in listOf(
            saved.copy(host = "bad host"), saved.copy(host = "bad/host"), saved.copy(host = "bad\u0000host"),
            saved.copy(username = "user\u0000name"), saved.copy(folder = "/bad\u0000folder"), saved.copy(password = " \n"),
        )) {
            settings.write(invalid).assertFailure()

            assertEquals(saved, BackupSettingsStore(app(), mockDispatchers(Dispatchers.IO)).read().assertSuccess())
        }
    }

    @Test
    fun invalidPersistedConnectionsAreReportedWithoutRewritingTheFile() = runBlocking {
        val file = File(temporary.root, "backup-connection.json")
        val content = """{"host":"backup.example.com","port":"0","username":"user","password":"secret","folder":"/"}"""
        file.writeText(content)

        BackupSettingsStore(app(), mockDispatchers(Dispatchers.IO)).read().assertFailure()

        assertEquals(content, file.readText())
    }

    @Test
    fun interruptedSavesPreserveTheDestinationAndAllowANewSave() = runBlocking {
        val directory = temporary.root
        val settings = BackupSettingsStore(app(directory), mockDispatchers(Dispatchers.IO))
        settings.write(saved).assertSuccess()
        val file = File(directory, "backup-connection.json")
        val committed = file.readText()
        val storage = FailingSettingsWrite(file)
        val replacement = saved.copy(host = "replacement.example.com")

        storage.install()
        try {
            BackupSettingsStore(app(directory), mockDispatchers(Dispatchers.IO)).write(replacement).assertFailure()
        } finally {
            storage.uninstall()
        }

        assertTrue("The failure must happen after writing starts", storage.wrotePartialData)
        assertEquals(committed, file.readText())
        assertFalse(Files.exists(File(directory, "backup-connection.json.new").toPath(), LinkOption.NOFOLLOW_LINKS))
        assertEquals(saved, BackupSettingsStore(app(directory), mockDispatchers(Dispatchers.IO)).read().assertSuccess())
        settings.write(replacement).assertSuccess()
        assertEquals(replacement, BackupSettingsStore(app(directory), mockDispatchers(Dispatchers.IO)).read().assertSuccess())
    }
}
