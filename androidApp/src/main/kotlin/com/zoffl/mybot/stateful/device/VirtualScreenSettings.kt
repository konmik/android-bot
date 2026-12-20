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
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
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
    connection: AdbConnection,
    dispatchers: AppDispatchers,
) {
    private val scope = CoroutineScope(Job() + dispatchers.io)
    private val policyLock = Mutex()
    private val stateful: Stateful<VirtualScreenSettingsState> = stateful(
        scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate),
        initial = VirtualScreenSettingsState(),
        reduce = { this },
        combined = emptyFlow<Unit>(),
    )
    val state: StateFlow<VirtualScreenSettingsState> = stateful.state

    init {
        scope.launch {
            var syncedGeneration: Long? = null
            var syncedAlwaysOn: Boolean? = null
            combine(
                state.map { if (it.loaded) it.alwaysOn else null }.distinctUntilChanged(),
                connection.state,
            ) { alwaysOn, conn -> alwaysOn to conn }.collect { (alwaysOn, conn) ->
                if (conn !is AdbConnectionState.Connected) {
                    syncedGeneration = null
                    syncedAlwaysOn = null
                    return@collect
                }
                if (alwaysOn == null) return@collect
                if (syncedGeneration == conn.generation && syncedAlwaysOn == alwaysOn) return@collect
                if (transport.setVirtualScreenAlwaysOn(alwaysOn) is Result.Success) {
                    syncedGeneration = conn.generation
                    syncedAlwaysOn = alwaysOn
                }
            }
        }
    }

    suspend fun ensureLoaded() {
        policyLock.withLock {
            if (state.value.loaded) return
            val enabled = settings.isVirtualScreenAlwaysOn().getOrElse { false }
            stateful.update { copy(loaded = true, alwaysOn = enabled) }
        }
    }

    suspend fun setAlwaysOn(enabled: Boolean): Result<Unit, String> = policyLock.withLock {
        stateful.update { copy(saving = true, error = null) }
        try {
            settings.setVirtualScreenAlwaysOn(enabled).handleFailure { message ->
                stateful.update { copy(saving = false, error = message) }
                return@withLock Result.Failure(message)
            }
            stateful.update { copy(loaded = true, alwaysOn = enabled, saving = false, error = null) }
            Result.Success(Unit)
        } finally {
            stateful.update { if (saving) copy(saving = false) else this }
        }
    }
}
