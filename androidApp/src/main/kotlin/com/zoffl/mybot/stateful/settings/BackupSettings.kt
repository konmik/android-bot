package com.zoffl.mybot.stateful.settings

import com.zoffl.mybot.gateway.settings.BackupConnection
import com.zoffl.mybot.gateway.settings.BackupSettingsStore
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.map
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class BackupSettingsState(val connection: BackupConnection? = null, val error: String? = null)

class BackupSettings(private val store: BackupSettingsStore) {
    private val operations = Mutex()
    private val mutableState = MutableStateFlow(BackupSettingsState())
    val state = mutableState.asStateFlow()

    suspend fun load(): Result<BackupConnection, String> = operations.withLock {
        val result = store.read()
        mutableState.value = when (result) {
            is Result.Success -> BackupSettingsState(result.value)
            is Result.Failure -> mutableState.value.copy(error = result.error)
        }
        result
    }

    suspend fun save(value: BackupConnection): Result<Unit, String> = operations.withLock {
        store.write(value).map { saved -> mutableState.value = BackupSettingsState(saved) }
    }
}
