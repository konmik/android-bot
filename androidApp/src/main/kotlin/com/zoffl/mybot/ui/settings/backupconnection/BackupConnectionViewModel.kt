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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex

enum class BackupConnectionField { Host, Port, Username, Password, Folder }

sealed interface BackupConnectionStatus {
    data object Refreshing : BackupConnectionStatus
    data class Editing(@StringRes val errorRes: Int? = null, val edited: Boolean = false) : BackupConnectionStatus
    data object Saving : BackupConnectionStatus
    data object Saved : BackupConnectionStatus
}

sealed interface BackupConnectionUiState {
    data object Loading : BackupConnectionUiState
    data class Failed(@StringRes val errorRes: Int) : BackupConnectionUiState
    data class Loaded(
        val draft: BackupConnection,
        val status: BackupConnectionStatus = BackupConnectionStatus.Editing(),
    ) : BackupConnectionUiState
}

private fun applyBackupField(
    draft: BackupConnection,
    field: BackupConnectionField,
    value: String,
): BackupConnection = when (field) {
    BackupConnectionField.Host -> draft.copy(host = value)
    BackupConnectionField.Port -> draft.copy(port = value)
    BackupConnectionField.Username -> draft.copy(username = value)
    BackupConnectionField.Password -> draft.copy(password = value)
    BackupConnectionField.Folder -> draft.copy(folder = value)
}

private fun initialBackupConnectionState(storeState: BackupSettingsState): BackupConnectionUiState = when (storeState) {
    BackupSettingsState.Unloaded -> BackupConnectionUiState.Loading
    is BackupSettingsState.Loaded -> BackupConnectionUiState.Loaded(
        draft = storeState.connection,
        status = BackupConnectionStatus.Refreshing,
    )
    is BackupSettingsState.Failed -> if (storeState.connection != null) {
        BackupConnectionUiState.Loaded(
            draft = storeState.connection,
            status = BackupConnectionStatus.Refreshing,
        )
    } else {
        BackupConnectionUiState.Loading
    }
}

private fun reduceBackupConnectionState(
    current: BackupConnectionUiState,
    storeState: BackupSettingsState,
): BackupConnectionUiState = when (current) {
    BackupConnectionUiState.Loading -> initialBackupConnectionState(storeState)
    is BackupConnectionUiState.Failed -> when (storeState) {
        is BackupSettingsState.Loaded -> BackupConnectionUiState.Loaded(draft = storeState.connection)
        else -> current
    }
    is BackupConnectionUiState.Loaded -> reduceLoadedBackupConnectionState(current, storeState)
}

private fun reduceLoadedBackupConnectionState(
    current: BackupConnectionUiState.Loaded,
    storeState: BackupSettingsState,
): BackupConnectionUiState.Loaded = when (val status = current.status) {
    BackupConnectionStatus.Saved,
    BackupConnectionStatus.Saving,
    -> current
    BackupConnectionStatus.Refreshing -> when (storeState) {
        is BackupSettingsState.Loaded -> current.copy(draft = storeState.connection)
        is BackupSettingsState.Failed -> if (storeState.connection != null) {
            current.copy(draft = storeState.connection)
        } else {
            current
        }
        BackupSettingsState.Unloaded -> current
    }
    is BackupConnectionStatus.Editing -> when (storeState) {
        is BackupSettingsState.Loaded -> current.copy(
            draft = if (status.edited) current.draft else storeState.connection,
            status = if (status.errorRes == R.string.backup_error_load) status.copy(errorRes = null) else status,
        )
        is BackupSettingsState.Failed -> if (storeState.connection != null) {
            current.copy(draft = if (status.edited) current.draft else storeState.connection)
        } else {
            current
        }
        BackupSettingsState.Unloaded -> current
    }
}

private fun finishInitialBackupLoad(
    current: BackupConnectionUiState,
    storeState: BackupSettingsState,
): BackupConnectionUiState {
    if (current is BackupConnectionUiState.Loaded && current.status != BackupConnectionStatus.Refreshing) {
        return current
    }
    return when (storeState) {
        is BackupSettingsState.Loaded -> BackupConnectionUiState.Loaded(
            draft = storeState.connection,
            status = BackupConnectionStatus.Editing(),
        )
        is BackupSettingsState.Failed -> if (storeState.connection != null) {
            BackupConnectionUiState.Loaded(
                draft = storeState.connection,
                status = BackupConnectionStatus.Editing(errorRes = R.string.backup_error_load),
            )
        } else {
            BackupConnectionUiState.Failed(R.string.backup_error_load)
        }
        BackupSettingsState.Unloaded -> BackupConnectionUiState.Failed(R.string.backup_error_load)
    }
}

class BackupConnectionViewModel(private val store: BackupSettings) : ViewModel() {
    private val saveGate = Mutex()
    private val stateful: Stateful<BackupConnectionUiState> = stateful(
        scope = viewModelScope,
        initial = initialBackupConnectionState(store.state.value),
        reduce = { storeState -> reduceBackupConnectionState(this, storeState) },
        combined = store.state,
    )
    val state: StateFlow<BackupConnectionUiState> = stateful.state

    init {
        viewModelScope.launch {
            captureResult({ Unit }) { store.load() }
            currentCoroutineContext().ensureActive()
            val storeState = store.state.value
            stateful.update { finishInitialBackupLoad(this, storeState) }
        }
    }

    fun updateField(field: BackupConnectionField, value: String) {
        stateful.update {
            val loaded = this as? BackupConnectionUiState.Loaded ?: return@update this
            if (loaded.status !is BackupConnectionStatus.Editing) return@update this
            loaded.copy(
                draft = applyBackupField(loaded.draft, field, value),
                status = BackupConnectionStatus.Editing(edited = true),
            )
        }
    }

    fun submitSave() {
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            save()
        }
    }

    suspend fun save(): Result<BackupConnection, Int> {
        currentCoroutineContext().ensureActive()
        var outcome: Result<BackupConnection, Int> = Result.Failure(R.string.backup_error_save)
        val job = viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            if (!saveGate.tryLock()) return@launch
            try {
                val loaded = state.value as? BackupConnectionUiState.Loaded ?: return@launch
                val editing = loaded.status as? BackupConnectionStatus.Editing ?: return@launch
                val connection = loaded.draft.normalized()
                val validationError = connection.validationError()
                if (validationError != null) {
                    outcome = Result.Failure(validationError)
                    stateful.update {
                        val latest = this as? BackupConnectionUiState.Loaded ?: return@update this
                        if (latest.status !is BackupConnectionStatus.Editing) return@update this
                        latest.copy(status = editing.copy(errorRes = validationError))
                    }
                    return@launch
                }
                stateful.update {
                    val latest = this as? BackupConnectionUiState.Loaded ?: return@update this
                    if (latest.status !is BackupConnectionStatus.Editing) return@update this
                    latest.copy(status = BackupConnectionStatus.Saving)
                }
                var settled = false
                try {
                    val saved = captureResult({ R.string.backup_error_save }) {
                        store.save(connection)
                    }.flatMap { result ->
                        when (result) {
                            is Result.Success -> Result.Success(connection)
                            is Result.Failure -> Result.Failure(R.string.backup_error_save)
                        }
                    }
                    outcome = saved
                    settled = true
                    stateful.update {
                        val latest = this as? BackupConnectionUiState.Loaded ?: return@update this
                        when (saved) {
                            is Result.Success -> latest.copy(
                                draft = connection,
                                status = BackupConnectionStatus.Saved,
                            )
                            is Result.Failure -> latest.copy(
                                status = BackupConnectionStatus.Editing(errorRes = saved.error, edited = editing.edited),
                            )
                        }
                    }
                } finally {
                    if (!settled) {
                        stateful.update {
                            val latest = this as? BackupConnectionUiState.Loaded ?: return@update this
                            if (latest.status == BackupConnectionStatus.Saving) {
                                latest.copy(status = BackupConnectionStatus.Editing(edited = editing.edited))
                            } else {
                                this
                            }
                        }
                    }
                }
            } finally {
                saveGate.unlock()
            }
        }
        job.join()
        if (job.isCancelled) throw CancellationException("Backup connection save cancelled.")
        return outcome
    }
}
