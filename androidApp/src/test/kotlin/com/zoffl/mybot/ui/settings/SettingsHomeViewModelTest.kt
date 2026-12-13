package com.zoffl.mybot.ui.settings

import io.mockk.mockk
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every

import com.zoffl.mybot.fixtures.fixtureHome
import com.zoffl.mybot.util.Result

import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.gateway.backup.BackupFiles
import com.zoffl.mybot.gateway.backup.BackupSftp
import com.zoffl.mybot.stateful.device.DeviceControlState
import com.zoffl.mybot.stateful.device.DeviceState
import com.zoffl.mybot.stateful.readiness.Readiness
import kotlinx.coroutines.flow.MutableStateFlow
import com.zoffl.mybot.gateway.settings.BackupConnection
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.stateful.settings.BackupSettings
import com.zoffl.mybot.stateful.settings.BackupSettingsState
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.ExperimentalCoroutinesApi

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsHomeViewModelTest {
    private val configured = BackupConnection(host = "backup.example", username = "user", password = "secret")

    private class ConnectionScenario(read: suspend () -> Result<BackupConnection, String> = { Result.Success(BackupConnection()) }) {
        private val connection = MutableStateFlow(BackupSettingsState())
        val mock = mockk<BackupSettings> {
            every { state } returns connection
            coEvery { load() } coAnswers {
                val result = read()
                connection.value = when (result) {
                    is Result.Success -> BackupSettingsState(result.value)
                    is Result.Failure -> BackupSettingsState(error = result.error)
                }
                result
            }
            coEvery { save(any()) } coAnswers {
                connection.value = BackupSettingsState(firstArg())
                Result.Success(Unit)
            }
        }
    }

    private fun test(action: suspend TestScope.(ViewModelStore, CoroutineDispatcher) -> Unit) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val models = ViewModelStore()
        try { action(models, dispatcher) } finally { models.clear(); runCurrent(); Dispatchers.resetMain() }
    }

    private fun archiveFile(name: String) = mockk<BackupFiles> {
        every { create() } returns Result.Success(File(name))
        every { remove(any()) } returns Result.Success(Unit)
    }

    @Test
    fun homeLoadsTheConnectionOnCreationAndObservesCommittedChanges() = test { models, dispatcher ->
        val store = ConnectionScenario { Result.Success(BackupConnection(host = "first.example")) }
        val model = fixtureHome(ProviderScenario().mock, MutableStateFlow<DeviceState>(Readiness.NotSetUp),
            store.mock, dispatcher)
        models.put("home", model)
        runCurrent()
        assertEquals("first.example", model.state.value.connection?.host)
        store.mock.save(BackupConnection(host = "second.example"))
        runCurrent()
        assertFalse(model.state.value.loading)
        assertEquals("second.example", model.state.value.connection?.host)

        val reopened = fixtureHome(ProviderScenario().mock, MutableStateFlow<DeviceState>(Readiness.NotSetUp), store.mock, dispatcher)
        models.put("reopened", reopened)
        runCurrent()
        assertEquals("second.example", reopened.state.value.connection?.host)
        coVerify(exactly = 1) { store.mock.load() }
    }

    @Test
    fun connectionLoadingEndsWithTheReportedFailure() = test { models, dispatcher ->
        val response = CompletableDeferred<Result<BackupConnection, String>>()
        val store = ConnectionScenario { response.await() }
        val model = fixtureHome(ProviderScenario().mock, MutableStateFlow<DeviceState>(Readiness.NotSetUp), store.mock, dispatcher)
        models.put("home", model)
        runCurrent()
        assertTrue(model.state.value.loading)
        val error = "Could not load the backup settings."
        response.complete(Result.Failure(error))
        runCurrent()
        assertFalse(model.state.value.loading)
        assertEquals(error, model.state.value.error)
        assertNull(model.state.value.connection)
        coVerify(exactly = 1) { store.mock.load() }
    }

    @Test
    fun homeKeepsItsBackupRunningWithoutACompositionCallbackAndRejectsDuplicates() = test { models, dispatcher ->
        val uploaded = CompletableDeferred<Unit>()
        var uploads = 0
        val model = fixtureHome(
            ProviderScenario().mock,
            MutableStateFlow<DeviceState>(Readiness.NotSetUp),
            ConnectionScenario { Result.Success(configured) }.mock,
            dispatcher,
            files = archiveFile("saved.zip"),
            sftp = mockk<BackupSftp> { coEvery { upload(any(), any()) } coAnswers { uploads++; uploaded.await(); Result.Success(Unit) } },
        )
        models.put("home", model)
        model.runBackup(); model.runBackup(); runCurrent()
        assertEquals(1, uploads); assertTrue(model.state.value.backingUp)
        uploaded.complete(Unit); runCurrent()
        assertEquals("Backup saved as saved.zip.", model.state.value.notice)
        assertFalse(model.state.value.backingUp)
    }

    @Test
    fun aFailedBackupRemainsInItsOwnScreenAndCanBeRetried() = test { models, dispatcher ->
        var attempts = 0
        val model = fixtureHome(
            ProviderScenario().mock,
            MutableStateFlow<DeviceState>(Readiness.NotSetUp),
            ConnectionScenario { Result.Success(configured) }.mock,
            dispatcher,
            files = archiveFile("backup.zip"),
            sftp = mockk<BackupSftp> {
                coEvery { upload(any(), any()) } coAnswers {
                    attempts++
                    if (attempts == 1) Result.Failure("failed") else Result.Success(Unit)
                }
            },
        )
        models.put("home", model)
        runCurrent()
        model.runBackup(); runCurrent()
        assertNotNull(model.state.value.error); assertFalse(model.state.value.backingUp)
        model.runBackup(); runCurrent()
        assertNull(model.state.value.error); assertEquals("Backup saved as backup.zip.", model.state.value.notice)
    }

    @Test
    fun savingADifferentConnectionClearsThePreviousBackupFailure() = test { models, dispatcher ->
        val store = ConnectionScenario { Result.Success(BackupConnection(host = "first.example", username = "user", password = "secret")) }
        val sftp = mockk<BackupSftp> { coEvery { upload(any(), any()) } returns Result.Failure("failed") }
        val model = fixtureHome(ProviderScenario().mock, MutableStateFlow<DeviceState>(Readiness.NotSetUp), store.mock, dispatcher, sftp = sftp)
        models.put("home", model)
        runCurrent()
        model.runBackup()
        runCurrent()
        assertNotNull(model.state.value.error)

        store.mock.save(BackupConnection(host = "second.example", username = "user", password = "secret"))
        runCurrent()
        assertNull(model.state.value.error)
    }

    @Test
    fun homeObservesProviderAndDeviceChanges() = test { models, dispatcher ->
        val providers = ProviderScenario()
        val device = MutableStateFlow<DeviceState>(Readiness.NotSetUp)
        val model = fixtureHome(providers.mock, device, ConnectionScenario().mock, dispatcher)
        models.put("home", model)
        val catalog = ProviderCatalog(scope = "all")
        providers.state.value = providerFixtureState(catalog)
        device.value = Readiness.Ready(DeviceControlState())
        runCurrent()
        assertEquals(providers.state.value, model.state.value.providers)
        assertEquals(device.value, model.state.value.device)
    }

    @Test
    fun backupShowsAFriendlyMessageWhenStorageRejectsTheRequest() = test { models, dispatcher ->
        val failure = "Connection closed by remote host."
        val store = ConnectionScenario { Result.Success(BackupConnection(host = "saved.example.com", username = "user", password = "fixture")) }
        val model = fixtureHome(
            ProviderScenario().mock,
            MutableStateFlow<DeviceState>(Readiness.NotSetUp),
            store.mock,
            dispatcher,
            sftp = mockk<BackupSftp> { coEvery { upload(any(), any()) } coAnswers { Result.Failure(failure) } },
        )
        models.put("home", model)
        runCurrent()
        model.runBackup()
        runCurrent()
        assertEquals("Could not complete the backup. Check the saved connection and try again.", model.state.value.error)
        assertFalse(model.state.value.backingUp)
        assertNull(model.state.value.notice)
    }

    @Test
    fun unexpectedBackupFailureReleasesTheScreenForRetry() = test { models, dispatcher ->
        var attempts = 0
        val model = fixtureHome(
            ProviderScenario().mock,
            MutableStateFlow<DeviceState>(Readiness.NotSetUp),
            ConnectionScenario { Result.Success(configured) }.mock,
            dispatcher,
            files = archiveFile("retried.zip"),
            sftp = mockk<BackupSftp> {
                coEvery { upload(any(), any()) } coAnswers {
                    if (++attempts == 1) throw IllegalStateException("transport failed")
                    Result.Success(Unit)
                }
            },
        )
        models.put("home", model)
        runCurrent()
        model.runBackup()
        runCurrent()
        assertNotNull(model.state.value.error)
        assertFalse(model.state.value.backingUp)
        model.runBackup()
        runCurrent()
        assertNull(model.state.value.error)
        assertEquals("Backup saved as retried.zip.", model.state.value.notice)
    }

    @Test
    fun leavingTheSettingsEntryCancelsItsBackupWithoutReportingSuccess() = test { models, dispatcher ->
        var cancelled = false
        val model = fixtureHome(
            ProviderScenario().mock,
            MutableStateFlow<DeviceState>(Readiness.NotSetUp),
            ConnectionScenario { Result.Success(configured) }.mock,
            dispatcher,
            sftp = mockk<BackupSftp> {
                coEvery { upload(any(), any()) } coAnswers {
                    try { awaitCancellation() } finally { cancelled = true }
                }
            },
        )
        models.put("home", model)
        model.runBackup()
        runCurrent()
        assertTrue(model.state.value.backingUp)
        models.clear()
        runCurrent()
        assertTrue(cancelled)
        assertNull(model.state.value.error)
        assertNull(model.state.value.notice)
    }

}
