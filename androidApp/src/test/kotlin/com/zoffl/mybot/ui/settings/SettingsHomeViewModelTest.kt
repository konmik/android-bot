package com.zoffl.mybot.ui.settings

import androidx.lifecycle.ViewModelStore
import com.zoffl.mybot.backup.BackupTransfer
import com.zoffl.mybot.chat.ChatPhase
import com.zoffl.mybot.chat.ChatState
import com.zoffl.mybot.settings.BackupConnection
import com.zoffl.mybot.settings.BackupConnectionStore
import com.zoffl.mybot.ui.AppState
import com.zoffl.mybot.ui.AppStateService
import com.zoffl.mybot.ui.settings.home.SettingsHomeViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.ExperimentalCoroutinesApi

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsHomeViewModelTest {
    private class Store(var saved: BackupConnection = BackupConnection()) : BackupConnectionStore {
        override suspend fun load() = saved
        override suspend fun save(value: BackupConnection) { saved = value }
    }

    private fun test(action: suspend TestScope.(ViewModelStore) -> Unit) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val models = ViewModelStore()
        try { action(models) } finally { models.clear(); runCurrent(); Dispatchers.resetMain() }
    }

    @Test
    fun homeReloadsPersistedConnectionWhenItsOwnEntryResumes() = test { models ->
        val store = Store(BackupConnection(host = "first.example"))
        val model = SettingsHomeViewModel(AppStateService(AppState(chat = ChatState(phase = ChatPhase.Ready))), store, BackupTransfer { "backup.tar.gz" })
        models.put("home", model)
        model.resume(); runCurrent(); assertEquals("first.example", model.state.value.connection?.host)
        store.saved = BackupConnection(host = "second.example")
        model.resume(); runCurrent(); assertEquals("second.example", model.state.value.connection?.host)
    }

    @Test
    fun homeKeepsItsBackupRunningWithoutACompositionCallbackAndRejectsDuplicates() = test { models ->
        val uploaded = CompletableDeferred<String>()
        var uploads = 0
        val model = SettingsHomeViewModel(AppStateService(AppState(chat = ChatState(phase = ChatPhase.Ready))), Store(), BackupTransfer { uploads++; uploaded.await() })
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
        val service = AppStateService(AppState(chat = ChatState(phase = ChatPhase.Responding)))
        val model = SettingsHomeViewModel(service, Store(), BackupTransfer { uploads++; "backup.tar.gz" })
        models.put("home", model)
        model.runBackup(); runCurrent()
        assertEquals(0, uploads); assertNotNull(model.state.value.error); assertFalse(model.state.value.backingUp)
    }

    @Test
    fun aFailedBackupRemainsInItsOwnScreenAndCanBeRetried() = test { models ->
        var attempts = 0
        val model = SettingsHomeViewModel(AppStateService(AppState(chat = ChatState(phase = ChatPhase.Ready))), Store(), BackupTransfer {
            attempts++
            if (attempts == 1) error("failed")
            "backup.tar.gz"
        })
        models.put("home", model)
        model.runBackup(); runCurrent()
        assertNotNull(model.state.value.error); assertFalse(model.state.value.backingUp)
        model.runBackup(); runCurrent()
        assertNull(model.state.value.error); assertEquals("Backup saved as backup.tar.gz.", model.state.value.notice)
    }
}
