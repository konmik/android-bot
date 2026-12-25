package com.zoffl.android.bot.stateful.device

import com.zoffl.android.bot.gateway.device.AdbSettingsStore
import com.zoffl.android.bot.gateway.device.AdbTransport
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.flatMap
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.map
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout

private const val VIRTUAL_SCREEN_SETTINGS_TIMEOUT_MS = 30_000L

sealed interface VirtualScreenSettingsState {
    data object Unloaded : VirtualScreenSettingsState
    data class Loaded(
        val alwaysOn: Boolean,
        val saving: Boolean = false,
    ) : VirtualScreenSettingsState
}

private data class AlwaysOnSyncState(
    val generation: Long? = null,
    val alwaysOn: Boolean? = null,
)

class VirtualScreenSettings(
    private val settings: AdbSettingsStore,
    private val transport: AdbTransport,
    connection: AdbConnection,
    dispatchers: AppDispatchers,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val policyLock = Mutex()
    private val mutableState = MutableStateFlow<VirtualScreenSettingsState>(VirtualScreenSettingsState.Unloaded)
    val state: StateFlow<VirtualScreenSettingsState> = mutableState.asStateFlow()

    init {
        scope.launch {
            var synced = AlwaysOnSyncState()
            combine(
                mutableState.map { (it as? VirtualScreenSettingsState.Loaded)?.alwaysOn }.distinctUntilChanged(),
                connection.state,
            ) { alwaysOn, conn -> alwaysOn to conn }.collect { (alwaysOn, conn) ->
                synced = syncAlwaysOnTransport(synced, alwaysOn, conn)
            }
        }
    }

    private suspend fun syncAlwaysOnTransport(
        synced: AlwaysOnSyncState,
        alwaysOn: Boolean?,
        conn: AdbConnectionState,
    ): AlwaysOnSyncState {
        if (conn !is AdbConnectionState.Connected) return AlwaysOnSyncState()
        if (alwaysOn == null) return synced
        return applyAlwaysOnIfChanged(synced, conn.generation, alwaysOn)
    }

    private suspend fun applyAlwaysOnIfChanged(
        synced: AlwaysOnSyncState,
        generation: Long,
        alwaysOn: Boolean,
    ): AlwaysOnSyncState {
        if (isAlreadySynced(synced, generation, alwaysOn)) return synced
        return nextAlwaysOnSyncState(transport.setVirtualScreenAlwaysOn(alwaysOn), synced, generation, alwaysOn)
    }

    private fun isAlreadySynced(synced: AlwaysOnSyncState, generation: Long, alwaysOn: Boolean): Boolean =
        synced.generation == generation && synced.alwaysOn == alwaysOn

    private fun nextAlwaysOnSyncState(
        result: Result<Unit, *>,
        synced: AlwaysOnSyncState,
        generation: Long,
        alwaysOn: Boolean,
    ): AlwaysOnSyncState = if (result is Result.Success) AlwaysOnSyncState(generation, alwaysOn) else synced

    suspend fun ensureLoaded() {
        if (mutableState.value is VirtualScreenSettingsState.Loaded) return
        currentCoroutineContext().ensureActive()
        val job = scope.launch {
            withTimeout(VIRTUAL_SCREEN_SETTINGS_TIMEOUT_MS) {
                policyLock.withLock {
                    if (mutableState.value is VirtualScreenSettingsState.Loaded) return@withLock
                    val enabled = captureResult("Could not read virtual screen setting.") {
                        settings.isVirtualScreenAlwaysOn()
                    }.flatMap { it }.getOrElse { false }
                    mutableState.update { VirtualScreenSettingsState.Loaded(alwaysOn = enabled) }
                }
            }
        }
        job.join()
        if (job.isCancelled) throw CancellationException("Virtual screen settings load was cancelled.")
    }

    suspend fun setAlwaysOn(enabled: Boolean): Result<Unit, String> {
        currentCoroutineContext().ensureActive()
        tryBeginAlwaysOnSave().handleFailure { return Result.Failure(it) }
        var result: Result<Unit, String> = Result.Failure("Could not save the virtual screen setting.")
        val job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            result = persistAlwaysOn(enabled)
        }
        job.join()
        if (job.isCancelled) throw CancellationException("Virtual screen save was cancelled.")
        return result
    }

    private fun tryBeginAlwaysOnSave(): Result<Unit, String> {
        val previous = mutableState.getAndUpdate { current ->
            if (current is VirtualScreenSettingsState.Loaded && !current.saving) current.copy(saving = true) else current
        }
        if (previous !is VirtualScreenSettingsState.Loaded) return Result.Failure("Virtual screen setting is still loading.")
        if (previous.saving) return Result.Failure("Virtual screen setting is already saving.")
        return Result.Success(Unit)
    }

    private suspend fun persistAlwaysOn(enabled: Boolean): Result<Unit, String> = try {
        val written = withTimeout(VIRTUAL_SCREEN_SETTINGS_TIMEOUT_MS) {
            policyLock.withLock {
                captureResult("Could not save the virtual screen setting.") {
                    settings.setVirtualScreenAlwaysOn(enabled)
                }.flatMap { it }
            }
        }
        written.map { mutableState.update { VirtualScreenSettingsState.Loaded(alwaysOn = enabled, saving = false) } }
    } finally {
        clearSavingState()
    }

    private fun clearSavingState() {
        mutableState.update { current ->
            if (current is VirtualScreenSettingsState.Loaded && current.saving) current.copy(saving = false) else current
        }
    }
}
