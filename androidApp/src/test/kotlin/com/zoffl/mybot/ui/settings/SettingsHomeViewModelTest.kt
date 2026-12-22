package com.zoffl.mybot.ui.settings

import io.mockk.mockk
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every

import com.zoffl.mybot.R
import com.zoffl.mybot.fixtures.fixtureHome
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.UiText

import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.gateway.backup.BackupArchive
import com.zoffl.mybot.gateway.backup.BackupArtifact
import com.zoffl.mybot.gateway.backup.BackupSftp
import com.zoffl.mybot.stateful.device.DeviceControlState
import com.zoffl.mybot.stateful.device.DeviceState
import com.zoffl.mybot.stateful.readiness.Readiness
import kotlinx.coroutines.flow.MutableStateFlow
import com.zoffl.mybot.gateway.settings.AvailableModel
import com.zoffl.mybot.gateway.settings.BackupConnection
import com.zoffl.mybot.gateway.settings.ModelProvider
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.modelRefOf
import com.zoffl.mybot.stateful.settings.BackupSettings
import com.zoffl.mybot.stateful.settings.BackupSettingsState
import com.zoffl.mybot.ui.settings.home.BackupRowState
import java.io.File
import kotlin.test.assertIs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.ExperimentalCoroutinesApi

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsHomeViewModelTest {
    private val configured = BackupConnection(host = "backup.example", username = "user", password = "secret")

    private class ConnectionScenario(read: suspend () -> Result<BackupConnection, String> = { Result.Success(BackupConnection()) }) {
        private val connection = MutableStateFlow<BackupSettingsState>(BackupSettingsState.Unloaded)
        val mock = mockk<BackupSettings> {
            every { state } returns connection
            coEvery { load() } coAnswers {
                val result = read()
                connection.value = when (result) {
                    is Result.Success -> BackupSettingsState.Loaded(result.value)
                    is Result.Failure -> BackupSettingsState.Failed(error = result.error)
                }
                result
            }
            coEvery { save(any()) } coAnswers {
                connection.value = BackupSettingsState.Loaded(firstArg())
                Result.Success(Unit)
            }
        }
    }

    private fun test(action: suspend TestScope.(ViewModelStore) -> Unit) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val models = ViewModelStore()
        try { action(models) } finally { models.clear(); runCurrent(); Dispatchers.resetMain() }
    }

    private fun archiveNamed(name: String) = mockk<BackupArchive> {
        coEvery { create() } returns Result.Success(BackupArtifact(name))
        coEvery { remove(any()) } returns Result.Success(Unit)
    }

    @Test
    fun homeLoadsTheConnectionOnCreationAndObservesCommittedChanges() = test { models ->
        val store = ConnectionScenario { Result.Success(BackupConnection(host = "first.example")) }
        val model = fixtureHome(ProviderScenario().mock, MutableStateFlow<DeviceState>(Readiness.NotSetUp), store.mock)
        models.put("home", model)
        runCurrent()
        assertEquals(UiText.Literal("first.example"), assertIs<BackupRowState.Ready>(model.state.value.backup).hostSummary)
        store.mock.save(BackupConnection(host = "second.example"))
        runCurrent()
        assertEquals(UiText.Literal("second.example"), assertIs<BackupRowState.Ready>(model.state.value.backup).hostSummary)

        val reopened = fixtureHome(ProviderScenario().mock, MutableStateFlow<DeviceState>(Readiness.NotSetUp), store.mock)
        models.put("reopened", reopened)
        runCurrent()
        assertEquals(UiText.Literal("second.example"), assertIs<BackupRowState.Ready>(reopened.state.value.backup).hostSummary)
        coVerify(exactly = 1) { store.mock.load() }
    }

    @Test
    fun connectionLoadingEndsWithTheReportedFailure() = test { models ->
        val response = CompletableDeferred<Result<BackupConnection, String>>()
        val store = ConnectionScenario { response.await() }
        val model = fixtureHome(ProviderScenario().mock, MutableStateFlow<DeviceState>(Readiness.NotSetUp), store.mock)
        models.put("home", model)
        runCurrent()
        assertIs<BackupRowState.Loading>(model.state.value.backup)
        val error = "Could not load the backup settings."
        response.complete(Result.Failure(error))
        runCurrent()
        val ready = assertIs<BackupRowState.Ready>(model.state.value.backup)
        assertEquals(UiText.Resource(R.string.backup_error_load), ready.backupSummary)
        assertEquals(null, ready.hostSummary)
        coVerify(exactly = 1) { store.mock.load() }
    }

    @Test
    fun homeKeepsItsBackupRunningWithoutACompositionCallbackAndRejectsDuplicates() = test { models ->
        val uploaded = CompletableDeferred<Unit>()
        var uploads = 0
        val model = fixtureHome(
            ProviderScenario().mock,
            MutableStateFlow<DeviceState>(Readiness.NotSetUp),
            ConnectionScenario { Result.Success(configured) }.mock,
            archive = archiveNamed("saved.zip"),
            sftp = mockk<BackupSftp> { coEvery { upload(any(), any()) } coAnswers { uploads++; uploaded.await(); Result.Success(Unit) } },
        )
        models.put("home", model)
        val first = async(start = CoroutineStart.UNDISPATCHED) { model.runBackup() }
        val second = async(start = CoroutineStart.UNDISPATCHED) { model.runBackup() }
        runCurrent()
        assertEquals(1, uploads); assertTrue(model.state.value.backingUp)
        uploaded.complete(Unit); runCurrent()
        first.await(); second.await()
        assertEquals(UiText.Resource(R.string.settings_home_backup_saved, listOf("saved.zip")), assertIs<BackupRowState.Ready>(model.state.value.backup).backupSummary)
        assertFalse(model.state.value.backingUp)
    }

    @Test
    fun aFailedBackupRemainsInItsOwnScreenAndCanBeRetried() = test { models ->
        var attempts = 0
        val model = fixtureHome(
            ProviderScenario().mock,
            MutableStateFlow<DeviceState>(Readiness.NotSetUp),
            ConnectionScenario { Result.Success(configured) }.mock,
            archive = archiveNamed("backup.zip"),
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
        assertEquals(UiText.Resource(R.string.settings_home_backup_failed), assertIs<BackupRowState.Ready>(model.state.value.backup).backupSummary)
        assertFalse(model.state.value.backingUp)
        model.runBackup(); runCurrent()
        assertEquals(UiText.Resource(R.string.settings_home_backup_saved, listOf("backup.zip")), assertIs<BackupRowState.Ready>(model.state.value.backup).backupSummary)
    }

    @Test
    fun savingADifferentConnectionClearsThePreviousBackupFailure() = test { models ->
        val store = ConnectionScenario { Result.Success(BackupConnection(host = "first.example", username = "user", password = "secret")) }
        val sftp = mockk<BackupSftp> { coEvery { upload(any(), any()) } returns Result.Failure("failed") }
        val model = fixtureHome(ProviderScenario().mock, MutableStateFlow<DeviceState>(Readiness.NotSetUp), store.mock, sftp = sftp)
        models.put("home", model)
        runCurrent()
        model.runBackup()
        runCurrent()
        assertEquals(UiText.Resource(R.string.settings_home_backup_failed), assertIs<BackupRowState.Ready>(model.state.value.backup).backupSummary)

        store.mock.save(BackupConnection(host = "second.example", username = "user", password = "secret"))
        runCurrent()
        assertEquals(UiText.Resource(R.string.settings_home_backup_summary_default), assertIs<BackupRowState.Ready>(model.state.value.backup).backupSummary)
    }

    @Test
    fun homeObservesProviderAndDeviceChanges() = test { models ->
        val providers = ProviderScenario()
        val device = MutableStateFlow<DeviceState>(Readiness.NotSetUp)
        val model = fixtureHome(providers.mock, device, ConnectionScenario().mock)
        models.put("home", model)
        val available = AvailableModel("fixture", "model", "Model")
        val catalog = ProviderCatalog(
            providers = listOf(ModelProvider("fixture", "Fixture", true, emptyList(), null)),
            models = listOf(available),
            defaultModel = modelRefOf(available),
        )
        providers.state.value = providerFixtureState(catalog)
        device.value = Readiness.Ready(DeviceControlState())
        runCurrent()
        assertEquals(UiText.Resource(R.string.common_pair_slash, listOf("Model", "Fixture")), model.state.value.defaultModelSummary)
        assertTrue(model.state.value.deviceConnected)
    }

    @Test
    fun backupShowsAFriendlyMessageWhenStorageRejectsTheRequest() = test { models ->
        val failure = "Connection closed by remote host."
        val store = ConnectionScenario { Result.Success(BackupConnection(host = "saved.example.com", username = "user", password = "fixture")) }
        val model = fixtureHome(
            ProviderScenario().mock,
            MutableStateFlow<DeviceState>(Readiness.NotSetUp),
            store.mock,
            sftp = mockk<BackupSftp> { coEvery { upload(any(), any()) } coAnswers { Result.Failure(failure) } },
        )
        models.put("home", model)
        runCurrent()
        model.runBackup()
        runCurrent()
        assertEquals(UiText.Resource(R.string.settings_home_backup_failed), assertIs<BackupRowState.Ready>(model.state.value.backup).backupSummary)
        assertFalse(model.state.value.backingUp)
    }

    @Test
    fun unexpectedBackupFailureReleasesTheScreenForRetry() = test { models ->
        var attempts = 0
        val model = fixtureHome(
            ProviderScenario().mock,
            MutableStateFlow<DeviceState>(Readiness.NotSetUp),
            ConnectionScenario { Result.Success(configured) }.mock,
            archive = archiveNamed("retried.zip"),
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
        assertEquals(UiText.Resource(R.string.settings_home_backup_failed), assertIs<BackupRowState.Ready>(model.state.value.backup).backupSummary)
        assertFalse(model.state.value.backingUp)
        model.runBackup()
        runCurrent()
        assertEquals(UiText.Resource(R.string.settings_home_backup_saved, listOf("retried.zip")), assertIs<BackupRowState.Ready>(model.state.value.backup).backupSummary)
    }

    @Test
    fun cancellingTheBackupStopsItWithoutReportingSuccess() = test { models ->
        var cancelled = false
        val model = fixtureHome(
            ProviderScenario().mock,
            MutableStateFlow<DeviceState>(Readiness.NotSetUp),
            ConnectionScenario { Result.Success(configured) }.mock,
            sftp = mockk<BackupSftp> {
                coEvery { upload(any(), any()) } coAnswers {
                    try { awaitCancellation() } finally { cancelled = true }
                }
            },
        )
        models.put("home", model)
        val running = launch(start = CoroutineStart.UNDISPATCHED) { model.runBackup() }
        runCurrent()
        assertTrue(model.state.value.backingUp)
        running.cancel()
        runCurrent()
        assertTrue(cancelled)
        assertFalse(model.state.value.backingUp)
        assertEquals(UiText.Resource(R.string.settings_home_backup_summary_default), assertIs<BackupRowState.Ready>(model.state.value.backup).backupSummary)
    }

}
