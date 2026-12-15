package com.zoffl.mybot.stateful.settings

import com.zoffl.mybot.gateway.settings.BackupConnection
import com.zoffl.mybot.gateway.settings.BackupSettingsStore
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.map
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

class BackupSettings(private val store: BackupSettingsStore) {
    private val mutableState = MutableStateFlow<BackupSettingsState>(BackupSettingsState.Unloaded)
    val state: StateFlow<BackupSettingsState> = mutableState.asStateFlow()

    suspend fun load(): Result<BackupConnection, String> {
        val result = store.read()
        mutableState.update { current ->
            when (result) {
                is Result.Success -> BackupSettingsState.Loaded(result.value)
                is Result.Failure -> BackupSettingsState.Failed(backupConnectionOf(current), result.error)
            }
        }
        return result
    }

    suspend fun save(value: BackupConnection): Result<Unit, String> = store.write(value).map { saved ->
        mutableState.update { BackupSettingsState.Loaded(saved) }
    }
}
