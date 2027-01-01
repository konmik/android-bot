package com.zoffl.android.bot.ui.settings

import androidx.lifecycle.ViewModelStore
import com.zoffl.android.bot.R
import com.zoffl.android.bot.fixtures.fixtureHome
import com.zoffl.android.bot.gateway.backup.BackupArchive
import com.zoffl.android.bot.gateway.backup.BackupArtifact
import com.zoffl.android.bot.gateway.backup.BackupSftp
import com.zoffl.android.bot.gateway.schedule.ScheduledTask
import com.zoffl.android.bot.gateway.schedule.TaskAction
import com.zoffl.android.bot.gateway.schedule.TaskSchedule
import com.zoffl.android.bot.gateway.settings.AvailableModel
import com.zoffl.android.bot.gateway.settings.BackupConnection
import com.zoffl.android.bot.gateway.settings.ModelProvider
import com.zoffl.android.bot.gateway.settings.ProviderCatalog
import com.zoffl.android.bot.gateway.settings.modelRefOf
import com.zoffl.android.bot.stateful.device.DeviceControlState
import com.zoffl.android.bot.stateful.device.DeviceState
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.stateful.schedule.ScheduleState
import com.zoffl.android.bot.stateful.schedule.ScheduleTasks
import com.zoffl.android.bot.stateful.settings.BackupSettings
import com.zoffl.android.bot.stateful.settings.BackupSettingsState
import com.zoffl.android.bot.stateful.settings.TelemetrySettings
import com.zoffl.android.bot.stateful.settings.TelemetrySettingsState
import com.zoffl.android.bot.ui.settings.home.BackupSectionState
import com.zoffl.android.bot.ui.settings.home.ScheduleSummaryState
import com.zoffl.android.bot.ui.settings.home.TelemetrySectionState
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.UiText
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlin.test.assertIs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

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
        assertEquals(UiText.Literal("first.example"), assertIs<BackupSectionState.Loaded>(model.state.value.backup).hostSummary)
        store.mock.save(BackupConnection(host = "second.example"))
        runCurrent()
        assertEquals(UiText.Literal("second.example"), assertIs<BackupSectionState.Loaded>(model.state.value.backup).hostSummary)

        val reopened = fixtureHome(ProviderScenario().mock, MutableStateFlow<DeviceState>(Readiness.NotSetUp), store.mock)
        models.put("reopened", reopened)
        runCurrent()
        assertEquals(UiText.Literal("second.example"), assertIs<BackupSectionState.Loaded>(reopened.state.value.backup).hostSummary)
        coVerify(exactly = 1) { store.mock.load() }
    }

    @Test
    fun connectionLoadingEndsWithTheReportedFailure() = test { models ->
        val response = CompletableDeferred<Result<BackupConnection, String>>()
        val store = ConnectionScenario { response.await() }
        val model = fixtureHome(ProviderScenario().mock, MutableStateFlow<DeviceState>(Readiness.NotSetUp), store.mock)
        models.put("home", model)
        runCurrent()
        assertIs<BackupSectionState.Loading>(model.state.value.backup)
        val error = "Could not load the backup settings."
        response.complete(Result.Failure(error))
        runCurrent()
        val loaded = assertIs<BackupSectionState.Loaded>(model.state.value.backup)
        assertEquals(UiText.Resource(R.string.backup_error_load), loaded.backupSummary)
        assertEquals(null, loaded.hostSummary)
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
        launch { model.runBackup() }
        launch { model.runBackup() }
        runCurrent()
        assertEquals(1, uploads); assertTrue(model.state.value.backingUp)
        uploaded.complete(Unit); runCurrent()
        assertEquals(
            UiText.Resource(R.string.settings_home_backup_saved, listOf("saved.zip")),
            assertIs<BackupSectionState.Loaded>(model.state.value.backup).backupSummary,
        )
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
        assertEquals(
            UiText.Resource(R.string.settings_home_backup_failed),
            assertIs<BackupSectionState.Loaded>(model.state.value.backup).backupSummary,
        )
        assertFalse(model.state.value.backingUp)
        model.runBackup(); runCurrent()
        assertEquals(
            UiText.Resource(R.string.settings_home_backup_saved, listOf("backup.zip")),
            assertIs<BackupSectionState.Loaded>(model.state.value.backup).backupSummary,
        )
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
        assertEquals(
            UiText.Resource(R.string.settings_home_backup_failed),
            assertIs<BackupSectionState.Loaded>(model.state.value.backup).backupSummary,
        )

        store.mock.save(BackupConnection(host = "second.example", username = "user", password = "secret"))
        runCurrent()
        assertEquals(
            UiText.Resource(R.string.settings_home_backup_summary_default),
            assertIs<BackupSectionState.Loaded>(model.state.value.backup).backupSummary,
        )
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
        assertEquals(UiText.Resource(R.string.common_pair_slash, listOf("Model", "Fixture")), model.state.value.connections.defaultModelSummary)
        assertTrue(model.state.value.connections.deviceConnected)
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
        assertEquals(
            UiText.Resource(R.string.settings_home_backup_failed),
            assertIs<BackupSectionState.Loaded>(model.state.value.backup).backupSummary,
        )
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
        assertEquals(
            UiText.Resource(R.string.settings_home_backup_failed),
            assertIs<BackupSectionState.Loaded>(model.state.value.backup).backupSummary,
        )
        assertFalse(model.state.value.backingUp)
        model.runBackup()
        runCurrent()
        assertEquals(
            UiText.Resource(R.string.settings_home_backup_saved, listOf("retried.zip")),
            assertIs<BackupSectionState.Loaded>(model.state.value.backup).backupSummary,
        )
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
        val running = launch { model.runBackup() }
        runCurrent()
        assertTrue(model.state.value.backingUp)
        running.cancel()
        runCurrent()
        assertTrue(cancelled)
    }

    @Test
    fun homeTracksScheduleSummaryStates() = test { models ->
        val scheduleState = MutableStateFlow<ScheduleState>(ScheduleState.Loading)
        val schedules = mockk<ScheduleTasks> {
            every { state } returns scheduleState
            coEvery { tasks() } returns Result.Success(emptyList())
        }
        val model = fixtureHome(
            ProviderScenario().mock,
            MutableStateFlow<DeviceState>(Readiness.NotSetUp),
            ConnectionScenario().mock,
            schedules = schedules,
        )
        models.put("home", model)
        assertEquals(ScheduleSummaryState.Loading, model.state.value.schedule)
        runCurrent()
        coVerify(exactly = 1) { schedules.tasks() }

        scheduleState.value = ScheduleState.Ready(emptyMap())
        runCurrent()
        assertEquals(ScheduleSummaryState.Ready(0), model.state.value.schedule)

        val running = ScheduledTask(
            id = "run-1",
            name = "Morning check",
            schedule = TaskSchedule.At("2030-01-01T08:00:00Z"),
            action = TaskAction.Pi("Check news"),
            cwd = "/workspace",
            generation = "g1",
            requestId = "r1",
            status = "running",
            nextRunAt = null,
        )
        val upcoming = ScheduledTask(
            id = "up-1",
            name = "Evening digest",
            schedule = TaskSchedule.Cron("0 18 * * *", "UTC"),
            action = TaskAction.Pi("Send digest"),
            cwd = "/workspace",
            generation = "g2",
            requestId = "r2",
            status = "scheduled",
            nextRunAt = "2030-01-01T18:00:00Z",
        )
        val cancelled = ScheduledTask(
            id = "old-1",
            name = "Old task",
            schedule = TaskSchedule.At("2029-01-01T08:00:00Z"),
            action = TaskAction.Pi("Old"),
            cwd = "/workspace",
            generation = "g3",
            requestId = "r3",
            status = "cancelled",
            nextRunAt = null,
        )
        scheduleState.value = ScheduleState.Ready(mapOf(running.id to running, upcoming.id to upcoming, cancelled.id to cancelled))
        runCurrent()
        assertEquals(ScheduleSummaryState.Ready(2), model.state.value.schedule)

        scheduleState.value = ScheduleState.Failed("Store error")
        runCurrent()
        assertEquals(ScheduleSummaryState.Unavailable, model.state.value.schedule)
    }

    @Test
    fun homeLoadsAndUpdatesTelemetrySetting() = test { models ->
        val telemetryState = MutableStateFlow<TelemetrySettingsState>(TelemetrySettingsState.Unloaded)
        val telemetry = mockk<TelemetrySettings> {
            every { state } returns telemetryState
            coEvery { load() } coAnswers {
                telemetryState.value = TelemetrySettingsState.Loaded(enabled = true)
                Result.Success(Unit)
            }
            coEvery { setEnabled(any()) } coAnswers {
                telemetryState.value = TelemetrySettingsState.Loaded(enabled = firstArg())
                Result.Success(Unit)
            }
        }
        val model = fixtureHome(
            ProviderScenario().mock,
            MutableStateFlow<DeviceState>(Readiness.NotSetUp),
            ConnectionScenario().mock,
            telemetry = telemetry,
        )
        models.put("home", model)
        assertEquals(TelemetrySectionState.Loading, model.state.value.telemetry)
        runCurrent()
        coVerify(exactly = 1) { telemetry.load() }
        assertEquals(TelemetrySectionState.Loaded(enabled = true), model.state.value.telemetry)

        assertEquals(Result.Success(Unit), model.setTelemetryEnabled(false))
        runCurrent()
        assertEquals(TelemetrySectionState.Loaded(enabled = false), model.state.value.telemetry)
        coVerify(exactly = 1) { telemetry.setEnabled(false) }

        telemetryState.value = TelemetrySettingsState.Failed("Load failed")
        runCurrent()
        assertEquals(TelemetrySectionState.Failed("Load failed"), model.state.value.telemetry)
    }
}
