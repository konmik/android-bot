package com.zoffl.mybot.ui.settings.backupconnection

import androidx.compose.ui.text.input.KeyboardType
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zoffl.mybot.gateway.settings.BackupConnection
import com.zoffl.mybot.gateway.settings.normalized
import com.zoffl.mybot.gateway.settings.validationError
import com.zoffl.mybot.stateful.settings.BackupSettings
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.flatMap
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class BackupField(val label: String, val keyboardType: KeyboardType) {
    Host("Backup host", KeyboardType.Uri),
    Port("Backup port", KeyboardType.Number),
    Username("Backup username", KeyboardType.Text),
    Password("Backup password", KeyboardType.Password),
    Folder("Backup folder", KeyboardType.Text);

    fun read(connection: BackupConnection): String = when (this) {
        Host -> connection.host
        Port -> connection.port
        Username -> connection.username
        Password -> connection.password
        Folder -> connection.folder
    }

    fun update(draft: BackupConnection, value: String): BackupConnection = when (this) {
        Host -> draft.copy(host = value)
        Port -> draft.copy(port = value)
        Username -> draft.copy(username = value)
        Password -> draft.copy(password = value)
        Folder -> draft.copy(folder = value)
    }
}

data class BackupConnectionUiState(
    val connection: BackupConnection? = null,
    val loading: Boolean = true,
    val error: String? = null,
)

class BackupConnectionViewModel(private val store: BackupSettings) : ViewModel() {
    private val mutableState = MutableStateFlow(BackupConnectionUiState())
    val state = mutableState.asStateFlow()

    init {
        viewModelScope.launch {
            val result = store.load()
            currentCoroutineContext().ensureActive()
            mutableState.update { current ->
                when (result) {
                    is Result.Success -> current.copy(connection = result.value, loading = false)
                    is Result.Failure -> current.copy(error = "Could not load the backup settings.", loading = false)
                }
            }
        }
    }

    suspend fun save(draft: BackupConnection): Result<BackupConnection, String> {
        val connection = draft.normalized()
        connection.validationError()?.let { return Result.Failure(it) }
        val result = captureResult("Could not save the backup settings. Try again.") {
            store.save(connection)
        }.flatMap { saved ->
            when (saved) {
                is Result.Success -> Result.Success(connection)
                is Result.Failure -> Result.Failure("Could not save the backup settings. Try again.")
            }
        }
        currentCoroutineContext().ensureActive()
        if (result is Result.Success) mutableState.update { it.copy(connection = connection) }
        return result
    }
}
