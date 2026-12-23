package com.zoffl.mybot.stateful.device

import com.zoffl.mybot.gateway.device.AdbSettingsStore
import com.zoffl.mybot.gateway.device.AdbTransport
import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.flatMap
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.map
import com.zoffl.mybot.util.stateful
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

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
    private val saveGate = Mutex()
    private val stateful: Stateful<VirtualScreenSettingsState> = stateful(
        scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate),
        initial = VirtualScreenSettingsState.Unloaded,
        reduce = { this },
        combined = emptyFlow<Unit>(),
    )
    val state: StateFlow<VirtualScreenSettingsState> = stateful.state

    init {
        scope.launch {
            var synced = AlwaysOnSyncState()
            combine(
                state.map { (it as? VirtualScreenSettingsState.Loaded)?.alwaysOn }.distinctUntilChanged(),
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
        if (state.value is VirtualScreenSettingsState.Loaded) return
        currentCoroutineContext().ensureActive()
        val job = scope.launch {
            policyLock.withLock {
                if (state.value is VirtualScreenSettingsState.Loaded) return@withLock
                val enabled = captureResult("Could not read virtual screen setting.") {
                    settings.isVirtualScreenAlwaysOn()
                }.flatMap { it }.getOrElse { false }
                stateful.update { VirtualScreenSettingsState.Loaded(alwaysOn = enabled) }
            }
        }
        job.join()
        if (job.isCancelled) throw CancellationException("Virtual screen settings load was cancelled.")
    }

    suspend fun setAlwaysOn(enabled: Boolean): Result<Unit, String> {
        currentCoroutineContext().ensureActive()
        if (state.value !is VirtualScreenSettingsState.Loaded) {
            return Result.Failure("Virtual screen setting is still loading.")
        }
        if (!saveGate.tryLock()) {
            return Result.Failure("Virtual screen setting is already saving.")
        }
        var result: Result<Unit, String> = Result.Failure("Could not save the virtual screen setting.")
        val job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                policyLock.withLock {
                    if (state.value !is VirtualScreenSettingsState.Loaded) return@withLock
                    stateful.update {
                        if (this is VirtualScreenSettingsState.Loaded) copy(saving = true) else this
                    }
                    try {
                        val written = captureResult("Could not save the virtual screen setting.") {
                            settings.setVirtualScreenAlwaysOn(enabled)
                        }.flatMap { it }
                        result = written.map {
                            stateful.update {
                                VirtualScreenSettingsState.Loaded(alwaysOn = enabled, saving = false)
                            }
                        }
                    } finally {
                        stateful.update {
                            if (this is VirtualScreenSettingsState.Loaded && saving) copy(saving = false) else this
                        }
                    }
                }
            } finally {
                saveGate.unlock()
            }
        }
        job.join()
        if (job.isCancelled) throw CancellationException("Virtual screen save was cancelled.")
        return result
    }
}
