package com.zoffl.mybot.stateful.settings

import android.util.Log
import com.zoffl.mybot.gateway.settings.BackupConnection
import com.zoffl.mybot.gateway.settings.BackupSettingsStore
import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.map
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout

private const val BACKUP_SETTINGS_SAVE_TIMEOUT_MS = 30_000L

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

class BackupSettings(
    private val store: BackupSettingsStore,
    dispatchers: AppDispatchers,
) {
    private val exceptionHandler = CoroutineExceptionHandler { _, error ->
        Log.e("BackupSettings", "Unexpected backup settings failure.", error)
    }
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io + exceptionHandler)
    private val operations = Mutex()
    private val saveGate = Mutex()
    private val mutableState = MutableStateFlow<BackupSettingsState>(BackupSettingsState.Unloaded)
    val state: StateFlow<BackupSettingsState> = mutableState.asStateFlow()

    suspend fun load(): Result<BackupConnection, String> {
        val result = operations.withLock { store.read() }
        mutableState.update { current ->
            when (result) {
                is Result.Success -> BackupSettingsState.Loaded(result.value)
                is Result.Failure -> BackupSettingsState.Failed(backupConnectionOf(current), result.error)
            }
        }
        return result
    }

    suspend fun save(value: BackupConnection): Result<Unit, String> {
        currentCoroutineContext().ensureActive()
        if (!saveGate.tryLock()) return Result.Failure("Could not save the backup settings.")
        var result: Result<Unit, String> = Result.Failure("Could not save the backup settings.")
        val job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val written = withTimeout(BACKUP_SETTINGS_SAVE_TIMEOUT_MS) {
                    operations.withLock {
                        captureResult("Could not save the backup settings.") {
                            store.write(value)
                        }.flatMap { it }
                    }
                }
                result = written.map { saved ->
                    mutableState.update { BackupSettingsState.Loaded(saved) }
                }
            } finally {
                saveGate.unlock()
            }
        }
        job.join()
        if (job.isCancelled) throw CancellationException("Backup settings save was cancelled.")
        return result
    }
}
