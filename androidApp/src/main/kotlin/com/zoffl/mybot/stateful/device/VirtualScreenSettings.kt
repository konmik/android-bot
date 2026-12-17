package com.zoffl.mybot.stateful.device

import com.zoffl.mybot.gateway.device.AdbSettingsStore
import com.zoffl.mybot.gateway.device.AdbTransport
import com.zoffl.mybot.util.AppDispatchers
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.Stateful
import com.zoffl.mybot.util.getOrElse
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.stateful
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class VirtualScreenSettingsState(
    val loaded: Boolean = false,
    val alwaysOn: Boolean = false,
    val saving: Boolean = false,
    val error: String? = null,
)

class VirtualScreenSettings(
    private val settings: AdbSettingsStore,
    private val transport: AdbTransport,
    private val connection: AdbConnection,
    dispatchers: AppDispatchers,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val policyLock = Mutex()
    private val syncSignals = Channel<Unit>(Channel.CONFLATED)
    private val stateful: Stateful<VirtualScreenSettingsState> = stateful(
        scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate),
        initial = VirtualScreenSettingsState(),
        reduce = { this },
        combined = emptyFlow<Unit>(),
    )
    val state: StateFlow<VirtualScreenSettingsState> = stateful.state

    init {
        scope.launch { ensureLoaded() }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            connection.state.collect {
                syncSignals.trySend(Unit)
            }
        }
        scope.launch {
            var syncedGeneration: Long? = null
            var syncedAlwaysOn: Boolean? = null
            for (signal in syncSignals) {
                while (true) {
                    val current = state.value
                    val conn = connection.state.value
                    if (conn !is AdbConnectionState.Connected) {
                        syncedGeneration = null
                        syncedAlwaysOn = null
                        break
                    }
                    if (!current.loaded) break
                    if (syncedGeneration == conn.generation && syncedAlwaysOn == current.alwaysOn) break
                    val result = transport.setVirtualScreenAlwaysOn(current.alwaysOn)
                    if (result is Result.Success) {
                        syncedGeneration = conn.generation
                        syncedAlwaysOn = current.alwaysOn
                    } else {
                        break
                    }
                }
            }
        }
    }

    suspend fun ensureLoaded() {
        policyLock.withLock {
            if (state.value.loaded) return
            val enabled = settings.isVirtualScreenAlwaysOn().getOrElse { false }
            stateful.update { copy(loaded = true, alwaysOn = enabled) }
            syncSignals.trySend(Unit)
        }
    }

    suspend fun setAlwaysOn(enabled: Boolean): Result<Unit, String> = policyLock.withLock {
        stateful.update { copy(saving = true, error = null) }
        settings.setVirtualScreenAlwaysOn(enabled).handleFailure { message ->
            stateful.update { copy(saving = false, error = message) }
            return@withLock Result.Failure(message)
        }
        stateful.update { copy(loaded = true, alwaysOn = enabled, saving = false, error = null) }
        syncSignals.trySend(Unit)
        Result.Success(Unit)
    }
}
