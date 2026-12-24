package com.zoffl.mybot.ui.settings.backupconnection

import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.R
import com.zoffl.mybot.gateway.settings.BackupConnection
import com.zoffl.mybot.gateway.settings.normalized
import com.zoffl.mybot.gateway.settings.validationError
import com.zoffl.mybot.stateful.settings.BackupSettings
import com.zoffl.mybot.stateful.settings.BackupSettingsState
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.stateful
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

enum class BackupConnectionField { Host, Port, Username, Password, Folder }

sealed interface BackupConnectionUiState {
    data object Loading : BackupConnectionUiState
    data class Failed(@StringRes val errorRes: Int) : BackupConnectionUiState
    data class Loaded(
        val connection: BackupConnection,
        @StringRes val loadErrorRes: Int? = null,
    ) : BackupConnectionUiState
}

private fun projectBackupConnectionState(storeState: BackupSettingsState): BackupConnectionUiState = when (storeState) {
    BackupSettingsState.Unloaded -> BackupConnectionUiState.Loading
    is BackupSettingsState.Loaded -> BackupConnectionUiState.Loaded(connection = storeState.connection)
    is BackupSettingsState.Failed -> if (storeState.connection != null) {
        BackupConnectionUiState.Loaded(connection = storeState.connection, loadErrorRes = R.string.backup_error_load)
    } else {
        BackupConnectionUiState.Failed(R.string.backup_error_load)
    }
}

class BackupConnectionViewModel(private val store: BackupSettings) : ViewModel() {
    private val stateful: Stateful<BackupConnectionUiState> = stateful(
        scope = viewModelScope,
        initial = projectBackupConnectionState(store.state.value),
        reduce = { storeState -> projectBackupConnectionState(storeState) },
        combined = store.state,
    )
    val state: StateFlow<BackupConnectionUiState> = stateful.state

    init {
        viewModelScope.launch {
            captureResult({ Unit }) { store.load() }
        }
    }

    suspend fun save(connection: BackupConnection): Result<BackupConnection, Int> {
        val normalized = connection.normalized()
        val validationError = normalized.validationError()
        if (validationError != null) return Result.Failure(validationError)
        return captureResult({ R.string.backup_error_save }) {
            store.save(normalized)
        }.flatMap { result ->
            when (result) {
                is Result.Success -> Result.Success(normalized)
                is Result.Failure -> Result.Failure(R.string.backup_error_save)
            }
        }
    }
}
