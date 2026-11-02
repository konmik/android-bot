package com.zoffl.mybot.settings

import android.app.Application
import android.util.AtomicFile
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.zoffl.mybot.gateway.settings.BackupSettings

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class BackupSettingsReadFailureTest {
    @get:Rule val directory = TemporaryFolder()

    @Test
    fun aNativeReadFailurePreservesTheSavedDestinationAndAllowsRetry() = runTest {
        val file = savedFile()
        val bytes = file.readBytes()
        val source = ReadFailure(file, IOException("Storage temporarily unavailable"))
        val settings = BackupSettings(source, StandardTestDispatcher(testScheduler))
        assertEquals("Could not load the backup settings.", settings.load().assertFailure())
        assertEquals(bytes.toList(), file.readBytes().toList())
        source.failure = null
        assertEquals("backup.example.test", settings.load().assertSuccess().host)
    }

    @Test
    fun cancellationRemainsCancellationAndDoesNotPoisonTheNextRead() = runTest {
        val cancelled = CancellationException("Owner closed")
        val source = ReadFailure(savedFile(), cancelled)
        val settings = BackupSettings(source, StandardTestDispatcher(testScheduler))
        try {
            settings.load().assertSuccess()
            fail("A cancelled read must remain cancelled")
        } catch (actual: CancellationException) {
            assertEquals(cancelled.message, actual.message)
        }
        source.failure = null
        assertEquals("backup-user", settings.load().assertSuccess().username)
    }

    private fun savedFile() = File(directory.root, "backup.json").apply {
        writeText("""{"host":"backup.example.test","port":"22","username":"backup-user","password":"secret","folder":"/archives"}""")
    }

    private class ReadFailure(file: File, var failure: Exception?) : AtomicFile(file) {
        override fun openRead(): FileInputStream {
            failure?.let { throw it }
            return super.openRead()
        }
    }
}
