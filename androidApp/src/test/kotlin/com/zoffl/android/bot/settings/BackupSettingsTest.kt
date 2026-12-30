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
import com.zoffl.android.bot.util.Result
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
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
            val settings = BackupSettings(BackupSettingsStore(app, mockDispatchers(Dispatchers.IO)))
            assertEquals(BackupConnection(), settings.load().assertSuccess())
            assertEquals(BackupConnection(), backupConnectionOf(settings.state.value))
            assertEquals("22", settings.load().assertSuccess().port)
            val connection = BackupConnection("backup.example.com", "2022", "test-user", " test-password ", "/backups")
            settings.save(connection).assertSuccess()
            assertEquals(connection, backupConnectionOf(settings.state.value))
            assertEquals(connection, BackupSettings(BackupSettingsStore(app, mockDispatchers(Dispatchers.IO))).load().assertSuccess())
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
                assertEquals(connection, BackupSettings(BackupSettingsStore(app, mockDispatchers(Dispatchers.IO))).load().assertSuccess())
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
            val settings = BackupSettings(BackupSettingsStore(app, mockDispatchers(Dispatchers.IO)))
            assertEquals(settings.load().assertFailure(), (settings.state.value as BackupSettingsState.Failed).error)
        } finally {
            directory.deleteRecursively()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun staleLoadCannotOverwriteNewerSavedState() = runTest {
        val releaseLoad = CompletableDeferred<Unit>()
        val stale = BackupConnection("old.example.com", "22", "old", "secret", "/old")
        val fresh = BackupConnection("new.example.com", "22", "new", "secret", "/new")
        val store = mockk<BackupSettingsStore> {
            coEvery { read() } coAnswers {
                releaseLoad.await()
                Result.Success(stale)
            }
            coEvery { write(fresh) } returns Result.Success(fresh)
        }
        val settings = BackupSettings(store)
        val loading = async { settings.load() }
        runCurrent()
        settings.save(fresh).assertSuccess()
        assertEquals(BackupSettingsState.Loaded(fresh), settings.state.value)
        releaseLoad.complete(Unit)
        assertEquals(stale, loading.await().assertSuccess())
        assertEquals(BackupSettingsState.Loaded(fresh), settings.state.value)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun overlappingSaveFailsAndTimedOutSaveReturnsFailureAndReleasesLock() = runTest {
        val directory = File(InstrumentationRegistry.getInstrumentation().targetContext.noBackupFilesDir, "backup-test-${System.nanoTime()}")
        val app = mockApp(directory)
        val dispatcher = StandardTestDispatcher(testScheduler)
        val first = BackupConnection("first.example.com", "22", "user", "secret", "/first")
        val second = BackupConnection("second.example.com", "22", "user", "secret", "/second")
        var blockNextDispatch = true
        var heldDispatch: Runnable? = null
        val gatedIo = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                if (blockNextDispatch) {
                    blockNextDispatch = false
                    heldDispatch = block
                    return
                }
                dispatcher.dispatch(context, block)
            }
        }
        try {
            val store = BackupSettingsStore(app, mockDispatchers(io = gatedIo, main = dispatcher, mainImmediate = dispatcher))
            val settings = BackupSettings(store)
            val timedOut = async { settings.save(first) }
            runCurrent()
            assertEquals("Could not save the backup settings. Try again.", settings.save(second).assertFailure())
            advanceTimeBy(30_000)
            runCurrent()
            heldDispatch?.let {
                heldDispatch = null
                dispatcher.dispatch(EmptyCoroutineContext, it)
            }
            runCurrent()
            assertEquals("Could not save the backup settings. Try again.", timedOut.await().assertFailure())
            settings.save(second).assertSuccess()
            runCurrent()
            assertEquals(BackupSettingsState.Loaded(second), settings.state.value)
        } finally {
            heldDispatch?.let { dispatcher.dispatch(EmptyCoroutineContext, it) }
            directory.deleteRecursively()
        }
    }
}
