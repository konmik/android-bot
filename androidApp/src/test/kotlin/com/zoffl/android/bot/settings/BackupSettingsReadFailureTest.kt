package com.zoffl.android.bot.settings

import com.zoffl.android.bot.fixtures.mockDispatchers
import android.app.Application
import android.util.AtomicFile
import com.zoffl.android.bot.gateway.settings.BackupConnection
import com.zoffl.android.bot.gateway.settings.BackupSettingsStore
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.settings.BackupSettings
import com.zoffl.android.bot.stateful.settings.BackupSettingsState
import io.mockk.EqMatcher
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.unmockkConstructor
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class BackupSettingsReadFailureTest {
    @get:Rule val directory = TemporaryFolder()

    @After
    fun restoreAtomicFile() {
        unmockkConstructor(AtomicFile::class)
    }

    @Test
    fun aNativeReadFailurePreservesTheSavedDestinationAndAllowsRetry() = runTest {
        val file = savedFile()
        val bytes = file.readBytes()
        mockkConstructor(AtomicFile::class)
        every { constructedWith<AtomicFile>(EqMatcher(file)).openRead() } throws IOException("Storage temporarily unavailable")
        val settings = BackupSettings(BackupSettingsStore(app(), mockDispatchers(StandardTestDispatcher(testScheduler))), mockDispatchers())
        assertEquals("Could not load the backup settings.", settings.load().assertFailure())
        assertEquals(BackupSettingsState.Failed(error = "Could not load the backup settings."), settings.state.value)
        assertEquals(bytes.toList(), file.readBytes().toList())
        every { constructedWith<AtomicFile>(EqMatcher(file)).openRead() } answers { callOriginal() }
        val loaded = settings.load().assertSuccess()
        assertEquals("backup.example.test", loaded.host)
        assertEquals(BackupSettingsState.Loaded(loaded), settings.state.value)
    }

    @Test
    fun aLaterReadFailureKeepsThePreviouslyPublishedConnection() = runTest {
        val file = savedFile()
        mockkConstructor(AtomicFile::class)
        val settings = BackupSettings(BackupSettingsStore(app(), mockDispatchers(StandardTestDispatcher(testScheduler))), mockDispatchers())
        val loaded = settings.load().assertSuccess()
        every { constructedWith<AtomicFile>(EqMatcher(file)).openRead() } throws IOException("Storage temporarily unavailable")
        val error = settings.load().assertFailure()
        assertEquals(BackupSettingsState.Failed(loaded, error), settings.state.value)
        val replacement = BackupConnection(" next.example.test ", " 2222 ", " next-user ", " secret ", " /next ")
        settings.save(replacement).assertSuccess()
        assertEquals(BackupSettingsState.Loaded(BackupConnection("next.example.test", "2222", "next-user", " secret ", "/next")), settings.state.value)
    }

    @Test
    fun cancellationRemainsCancellationAndDoesNotPoisonTheNextRead() = runTest {
        val file = savedFile()
        val cancelled = CancellationException("Owner closed")
        mockkConstructor(AtomicFile::class)
        every { constructedWith<AtomicFile>(EqMatcher(file)).openRead() } throws cancelled
        val settings = BackupSettings(BackupSettingsStore(app(), mockDispatchers(StandardTestDispatcher(testScheduler))), mockDispatchers())
        try {
            settings.load().assertSuccess()
            fail("A cancelled read must remain cancelled")
        } catch (actual: CancellationException) {
            assertEquals(cancelled.message, actual.message)
        }
        every { constructedWith<AtomicFile>(EqMatcher(file)).openRead() } answers { callOriginal() }
        assertEquals("backup-user", settings.load().assertSuccess().username)
    }

    private fun app() = mockk<Application> {
        every { noBackupFilesDir } returns directory.root
        every { getString(any()) } answers { RuntimeEnvironment.getApplication().getString(firstArg()) }
    }

    private fun savedFile() = File(directory.root, "backup-connection.json").apply {
        writeText("""{"host":"backup.example.test","port":"22","username":"backup-user","password":"secret","folder":"/archives"}""")
    }
}
