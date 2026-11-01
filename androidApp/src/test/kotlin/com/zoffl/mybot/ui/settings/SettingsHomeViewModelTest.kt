package com.zoffl.mybot.ui.settings

import com.zoffl.mybot.util.Result

import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.gateway.backup.BackupTransfer
import com.zoffl.mybot.stateful.chat.ChatPhase
import com.zoffl.mybot.stateful.chat.ChatState
import com.zoffl.mybot.stateful.device.DeviceControlState
import com.zoffl.mybot.stateful.device.DeviceState
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.stateful.settings.ProviderSetupState
import com.zoffl.mybot.stateful.projects.ProjectChatsState
import kotlinx.coroutines.flow.MutableStateFlow
import com.zoffl.mybot.gateway.settings.BackupConnection
import com.zoffl.mybot.gateway.settings.ProviderCatalog
import com.zoffl.mybot.gateway.settings.BackupConnectionStore
import com.zoffl.mybot.ui.settings.home.SettingsHomeViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.ExperimentalCoroutinesApi

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsHomeViewModelTest {
    @Test
    fun aThrownConnectionReadPublishesAnErrorAndCanBeRetried() = test { models ->
        var unavailable = true
        val store = object : BackupConnectionStore {
            override suspend fun load(): Result<BackupConnection, String> {
                if (unavailable) throw IllegalStateException("Connection unavailable")
                return Result.Success(BackupConnection(host = "recovered.example"))
            }
            override suspend fun save(value: BackupConnection): Result<Unit, String> = Result.Success(Unit)
        }
        val model = SettingsHomeViewModel(FakeProviderSession(), MutableStateFlow<DeviceState>(Readiness.NotSetUp),
            MutableStateFlow(ProjectChatsState()), store, BackupTransfer { Result.Success("backup.tar.gz") })
        models.put("home", model)
        model.resume()
        runCurrent()
        assertEquals("Could not load the backup settings.", model.state.value.error)
        assertFalse(model.state.value.loading)
        assertNull(model.state.value.connection)
        unavailable = false
        model.resume()
        runCurrent()
        assertEquals("recovered.example", model.state.value.connection?.host)
        assertNull(model.state.value.error)
        assertFalse(model.state.value.loading)
    }

    private class Store(var saved: BackupConnection = BackupConnection()) : BackupConnectionStore {
        override suspend fun load(): Result<BackupConnection, String> = Result.Success(saved)
        override suspend fun save(value: BackupConnection): Result<Unit, String> { saved = value; return Result.Success(Unit) }
    }

    private fun test(action: suspend TestScope.(ViewModelStore) -> Unit) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val models = ViewModelStore()
        try { action(models) } finally { models.clear(); runCurrent(); Dispatchers.resetMain() }
    }

    @Test
    fun homeReloadsPersistedConnectionWhenItsOwnEntryResumes() = test { models ->
        val store = Store(BackupConnection(host = "first.example"))
        val model = SettingsHomeViewModel(FakeProviderSession(), MutableStateFlow<DeviceState>(Readiness.NotSetUp), MutableStateFlow(ProjectChatsState(chat = ChatState(phase = ChatPhase.Ready))), store, BackupTransfer { Result.Success("backup.tar.gz") })
        models.put("home", model)
        model.resume(); runCurrent(); assertEquals("first.example", model.state.value.connection?.host)
        store.saved = BackupConnection(host = "second.example")
        model.resume(); runCurrent(); assertEquals("second.example", model.state.value.connection?.host)
    }

    @Test
    fun refreshingAKnownConnectionKeepsTheSettingsVisible() = test { models ->
        val refreshed = CompletableDeferred<Result<BackupConnection, String>>()
        var reads = 0
        val store = object : BackupConnectionStore {
            override suspend fun load(): Result<BackupConnection, String> =
                if (++reads == 1) Result.Success(BackupConnection(host = "first.example")) else refreshed.await()
            override suspend fun save(value: BackupConnection): Result<Unit, String> = Result.Success(Unit)
        }
        val model = SettingsHomeViewModel(FakeProviderSession(), MutableStateFlow<DeviceState>(Readiness.NotSetUp),
            MutableStateFlow(ProjectChatsState()), store, BackupTransfer { Result.Success("backup.tar.gz") })
        models.put("home", model)
        model.resume()
        runCurrent()
        model.resume()
        runCurrent()
        assertFalse(model.state.value.loading)
        assertEquals("first.example", model.state.value.connection?.host)
        refreshed.complete(Result.Success(BackupConnection(host = "second.example")))
        runCurrent()
        assertFalse(model.state.value.loading)
        assertEquals("second.example", model.state.value.connection?.host)
    }

    @Test
    fun connectionLoadingEndsOnFailureAndCanRestart() = test { models ->
        var response = CompletableDeferred<Result<BackupConnection, String>>()
        val store = object : BackupConnectionStore {
            override suspend fun load(): Result<BackupConnection, String> = response.await()
            override suspend fun save(value: BackupConnection): Result<Unit, String> = Result.Success(Unit)
        }
        val model = SettingsHomeViewModel(FakeProviderSession(), MutableStateFlow<DeviceState>(Readiness.NotSetUp), MutableStateFlow(ProjectChatsState()), store, BackupTransfer { Result.Success("backup.tar.gz") })
        models.put("home", model)
        assertTrue(model.state.value.loading)
        model.resume()
        runCurrent()
        assertTrue(model.state.value.loading)
        response.complete(Result.Failure("unavailable"))
        runCurrent()
        assertFalse(model.state.value.loading)
        assertNotNull(model.state.value.error)
        response = CompletableDeferred()
        model.resume()
        runCurrent()
        assertTrue(model.state.value.loading)
        assertNull(model.state.value.error)
        response.complete(Result.Success(BackupConnection(host = "saved.example")))
        runCurrent()
        assertFalse(model.state.value.loading)
        assertEquals("saved.example", model.state.value.connection?.host)
    }

    @Test
    fun replacementLoadsStartBeforeOldReadsFinishAndOnlyPublishTheLatestResult() = test { models ->
        val first = CompletableDeferred<Result<BackupConnection, String>>()
        val second = CompletableDeferred<Result<BackupConnection, String>>()
        var reads = 0
        val store = object : BackupConnectionStore {
            override suspend fun load(): Result<BackupConnection, String> = when (++reads) {
                1 -> withContext(NonCancellable) { first.await() }
                else -> second.await()
            }
            override suspend fun save(value: BackupConnection): Result<Unit, String> = Result.Success(Unit)
        }
        val model = SettingsHomeViewModel(FakeProviderSession(), MutableStateFlow<DeviceState>(Readiness.NotSetUp), MutableStateFlow(ProjectChatsState()), store, BackupTransfer { Result.Success("backup.tar.gz") })
        models.put("home", model)
        model.resume()
        runCurrent()
        model.resume()
        runCurrent()
        assertEquals(2, reads)
        assertFalse(first.isCompleted)
        second.complete(Result.Success(BackupConnection(host = "current.example")))
        runCurrent()
        assertEquals("current.example", model.state.value.connection?.host)
        assertFalse(model.state.value.loading)
        first.complete(Result.Failure("late failure"))
        runCurrent()
        assertEquals("current.example", model.state.value.connection?.host)
        assertNull(model.state.value.error)
        assertFalse(model.state.value.loading)
    }

    @Test
    fun homeKeepsItsBackupRunningWithoutACompositionCallbackAndRejectsDuplicates() = test { models ->
        val uploaded = CompletableDeferred<String>()
        var uploads = 0
        val model = SettingsHomeViewModel(FakeProviderSession(), MutableStateFlow<DeviceState>(Readiness.NotSetUp), MutableStateFlow(ProjectChatsState(chat = ChatState(phase = ChatPhase.Ready))), Store(), BackupTransfer { uploads++; Result.Success(uploaded.await()) })
        models.put("home", model)
        model.runBackup(); model.runBackup(); runCurrent()
        assertEquals(1, uploads); assertTrue(model.state.value.backingUp)
        uploaded.complete("saved.tar.gz"); runCurrent()
        assertEquals("Backup saved as saved.tar.gz.", model.state.value.notice)
        assertFalse(model.state.value.backingUp)
    }

    @Test
    fun chatWorkBlocksBackupWithoutStartingAStorageOperation() = test { models ->
        var uploads = 0
        val sessions = MutableStateFlow(ProjectChatsState(chat = ChatState(phase = ChatPhase.Responding)))
        val model = SettingsHomeViewModel(FakeProviderSession(), MutableStateFlow<DeviceState>(Readiness.NotSetUp), sessions, Store(), BackupTransfer { uploads++; Result.Success("backup.tar.gz") })
        models.put("home", model)
        model.runBackup(); runCurrent()
        assertEquals(0, uploads); assertNotNull(model.state.value.error); assertFalse(model.state.value.backingUp)
    }

    @Test
    fun aFailedBackupRemainsInItsOwnScreenAndCanBeRetried() = test { models ->
        var attempts = 0
        val model = SettingsHomeViewModel(FakeProviderSession(), MutableStateFlow<DeviceState>(Readiness.NotSetUp), MutableStateFlow(ProjectChatsState(chat = ChatState(phase = ChatPhase.Ready))), Store(), BackupTransfer {
            attempts++
            if (attempts == 1) Result.Failure("failed") else Result.Success("backup.tar.gz")
        })
        models.put("home", model)
        model.runBackup(); runCurrent()
        assertNotNull(model.state.value.error); assertFalse(model.state.value.backingUp)
        model.runBackup(); runCurrent()
        assertNull(model.state.value.error); assertEquals("Backup saved as backup.tar.gz.", model.state.value.notice)
    }
    @Test
    fun homeObservesItsOwnersAndBlocksBackupAsSoonAsChatStarts() = test { models ->
        val providers = FakeProviderSession()
        val device = MutableStateFlow<DeviceState>(Readiness.NotSetUp)
        val sessions = MutableStateFlow(ProjectChatsState(chat = ChatState(phase = ChatPhase.Ready)))
        var uploads = 0
        val model = SettingsHomeViewModel(providers, device, sessions, Store(), BackupTransfer {
            uploads++
            Result.Success("backup.tar.gz")
        })
        models.put("home", model)
        val catalog = ProviderCatalog(scope = "all")
        providers.state.value = providerFixtureState(catalog)
        device.value = Readiness.Ready(DeviceControlState())
        sessions.value = sessions.value.copy(chat = ChatState(phase = ChatPhase.Responding))
        model.runBackup()
        assertEquals(0, uploads)
        runCurrent()
        assertEquals(providers.state.value, model.state.value.providers)
        assertTrue(model.state.value.device is Readiness.Ready)
        assertTrue(model.state.value.actionsRunning)
        assertNotNull(model.state.value.error)
    }

    @Test
    fun backupReportsAnActionThatStartedAfterItsInitialAvailabilityCheck() = test { models ->
        val failure = "Actions are running. Wait until they finish before backing up."
        val model = SettingsHomeViewModel(FakeProviderSession(), MutableStateFlow<DeviceState>(Readiness.NotSetUp),
            MutableStateFlow(ProjectChatsState(chat = ChatState(phase = ChatPhase.Ready))), Store(), BackupTransfer { Result.Failure(failure) })
        models.put("home", model)
        model.runBackup()
        runCurrent()
        assertEquals(failure, model.state.value.error)
        assertFalse(model.state.value.backingUp)
        assertNull(model.state.value.notice)
    }

    @Test
    fun unexpectedBackupFailureReleasesTheScreenForRetry() = test { models ->
        var attempts = 0
        val model = SettingsHomeViewModel(FakeProviderSession(), MutableStateFlow<DeviceState>(Readiness.NotSetUp),
            MutableStateFlow(ProjectChatsState(chat = ChatState(phase = ChatPhase.Ready))), Store(), BackupTransfer {
                if (++attempts == 1) throw IllegalStateException("transport failed")
                Result.Success("retried.tar.gz")
            })
        models.put("home", model)
        model.runBackup()
        runCurrent()
        assertNotNull(model.state.value.error)
        assertFalse(model.state.value.backingUp)
        model.runBackup()
        runCurrent()
        assertNull(model.state.value.error)
        assertEquals("Backup saved as retried.tar.gz.", model.state.value.notice)
    }

    @Test
    fun leavingTheSettingsEntryCancelsItsBackupWithoutReportingSuccess() = test { models ->
        var cancelled = false
        val model = SettingsHomeViewModel(FakeProviderSession(), MutableStateFlow<DeviceState>(Readiness.NotSetUp),
            MutableStateFlow(ProjectChatsState(chat = ChatState(phase = ChatPhase.Ready))), Store(), BackupTransfer {
                try { awaitCancellation() } finally { cancelled = true }
            })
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
