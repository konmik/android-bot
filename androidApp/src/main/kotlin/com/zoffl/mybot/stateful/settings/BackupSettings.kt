package com.zoffl.mybot.stateful.settings

import com.zoffl.mybot.gateway.settings.BackupConnection
import com.zoffl.mybot.gateway.settings.BackupSettingsStore
import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.map
import com.zoffl.mybot.util.stateful
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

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
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val operations = Mutex()
    private val saveGate = Mutex()
    private val stateful: Stateful<BackupSettingsState> = stateful(
        scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate),
        initial = BackupSettingsState.Unloaded,
        reduce = { this },
        combined = emptyFlow<Unit>(),
    )
    val state: StateFlow<BackupSettingsState> = stateful.state

    suspend fun load(): Result<BackupConnection, String> = operations.withLock {
        val result = store.read()
        stateful.update {
            when (result) {
                is Result.Success -> BackupSettingsState.Loaded(result.value)
                is Result.Failure -> BackupSettingsState.Failed(backupConnectionOf(this), result.error)
            }
        }
        result
    }

    suspend fun save(value: BackupConnection): Result<Unit, String> {
        currentCoroutineContext().ensureActive()
        if (!saveGate.tryLock()) return Result.Failure("Could not save the backup settings.")
        var result: Result<Unit, String> = Result.Failure("Could not save the backup settings.")
        val job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                operations.withLock {
                    val written = captureResult("Could not save the backup settings.") {
                        store.write(value)
                    }.flatMap { it }
                    result = written.map { saved ->
                        stateful.update { BackupSettingsState.Loaded(saved) }
                    }
                }
            } finally {
                saveGate.unlock()
            }
        }
        job.join()
        return result
    }
}
