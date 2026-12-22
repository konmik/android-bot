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
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.stateful
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

sealed interface BackupConnectionUiState {
    data object Loading : BackupConnectionUiState
    data class Loaded(val connection: BackupConnection, @StringRes val errorRes: Int? = null) : BackupConnectionUiState
    data class Failed(@StringRes val errorRes: Int) : BackupConnectionUiState
}

private fun backupConnectionUiState(state: BackupSettingsState): BackupConnectionUiState = when (state) {
    BackupSettingsState.Unloaded -> BackupConnectionUiState.Loading
    is BackupSettingsState.Loaded -> BackupConnectionUiState.Loaded(state.connection)
    is BackupSettingsState.Failed -> if (state.connection != null) {
        BackupConnectionUiState.Loaded(state.connection, R.string.backup_error_load)
    } else {
        BackupConnectionUiState.Failed(R.string.backup_error_load)
    }
}

class BackupConnectionViewModel(private val store: BackupSettings) : ViewModel() {
    private val stateful: Stateful<BackupConnectionUiState> = stateful(
        scope = viewModelScope,
        initial = backupConnectionUiState(store.state.value),
        reduce = { backupConnectionUiState(it) },
        combined = store.state,
    )
    val state: StateFlow<BackupConnectionUiState> = stateful.state

    init {
        viewModelScope.launch { store.load().handleFailure { } }
    }

    suspend fun save(draft: BackupConnection): Result<BackupConnection, Int> {
        val connection = draft.normalized()
        connection.validationError()?.let { return Result.Failure(it) }
        return captureResult({ R.string.backup_error_save }) {
            store.save(connection)
        }.flatMap { saved ->
            when (saved) {
                is Result.Success -> Result.Success(connection)
                is Result.Failure -> Result.Failure(R.string.backup_error_save)
            }
        }
    }
}
