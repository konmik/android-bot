package com.zoffl.android.bot.stateful.settings

import com.zoffl.android.bot.gateway.settings.BackupConnection
import com.zoffl.android.bot.gateway.settings.BackupSettingsStore
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.map
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

sealed interface BackupSettingsState {
    data object Unloaded : BackupSettingsState
    data class Loaded(val connection: BackupConnection) : BackupSettingsState
    data class Failed(val connection: BackupConnection? = null, val error: String) : BackupSettingsState
}

fun backupConnectionOf(state: BackupSettingsState): BackupConnection? = when (state) {
    BackupSettingsState.Unloaded -> null
    is BackupSettingsState.Loaded -> state.connection
    is BackupSettingsState.Failed -> state.connection
}

private fun reduceBackupOutcome(
    current: BackupSettingsState,
    outcome: Result<BackupConnection, String>,
): BackupSettingsState = when (outcome) {
    is Result.Success -> BackupSettingsState.Loaded(outcome.value)
    is Result.Failure -> BackupSettingsState.Failed(backupConnectionOf(current), outcome.error)
}

class BackupSettings(
    private val store: BackupSettingsStore,
) {
    private val stateLock = Any()
    private val writeVersion = AtomicLong(0L)
    private val mutableState = MutableStateFlow<BackupSettingsState>(BackupSettingsState.Unloaded)
    val state: StateFlow<BackupSettingsState> = mutableState.asStateFlow()

    suspend fun load(): Result<BackupConnection, String> {
        val startVersion = writeVersion.get()
        val result = store.read()
        synchronized(stateLock) {
            if (writeVersion.get() == startVersion) {
                mutableState.update { current -> reduceBackupOutcome(current, result) }
            }
        }
        return result
    }

    suspend fun save(value: BackupConnection): Result<Unit, String> {
        val result = store.write(value)
        if (result is Result.Success) {
            synchronized(stateLock) {
                writeVersion.incrementAndGet()
                mutableState.update { BackupSettingsState.Loaded(result.value) }
            }
        }
        return result.map { }
    }
}
