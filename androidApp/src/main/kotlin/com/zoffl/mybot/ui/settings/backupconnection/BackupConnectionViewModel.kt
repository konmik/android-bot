package com.zoffl.mybot.ui.settings.backupconnection

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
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
    data class Loaded(val connection: BackupConnection, val error: String? = null) : BackupConnectionUiState
    data class Failed(val error: String) : BackupConnectionUiState
}

private fun backupConnectionUiState(state: BackupSettingsState): BackupConnectionUiState = when (state) {
    BackupSettingsState.Unloaded -> BackupConnectionUiState.Loading
    is BackupSettingsState.Loaded -> BackupConnectionUiState.Loaded(state.connection)
    is BackupSettingsState.Failed -> if (state.connection != null) {
        BackupConnectionUiState.Loaded(state.connection, "Could not load the backup settings.")
    } else {
        BackupConnectionUiState.Failed("Could not load the backup settings.")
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

    suspend fun save(draft: BackupConnection): Result<BackupConnection, String> {
        val connection = draft.normalized()
        connection.validationError()?.let { return Result.Failure(it) }
        return captureResult("Could not save the backup settings. Try again.") {
            store.save(connection)
        }.flatMap { saved ->
            when (saved) {
                is Result.Success -> Result.Success(connection)
                is Result.Failure -> Result.Failure("Could not save the backup settings. Try again.")
            }
        }
    }
}
