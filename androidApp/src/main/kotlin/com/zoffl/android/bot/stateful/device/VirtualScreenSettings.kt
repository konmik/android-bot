package com.zoffl.android.bot.stateful.device

import com.zoffl.android.bot.gateway.device.AdbSettingsStore
import com.zoffl.android.bot.gateway.device.AdbTransport
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.Stateful
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.flatMap
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.map
import com.zoffl.android.bot.util.stateful
import java.util.UUID
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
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

private data class VirtualScreenSettingsInternals(
    val preference: VirtualScreenSettingsState = VirtualScreenSettingsState.Unloaded,
    val connection: AdbConnectionState = AdbConnectionState.Disconnected(),
    val saveToken: String? = null,
)

class VirtualScreenSettings(
    private val settings: AdbSettingsStore,
    private val transport: AdbTransport,
    connection: AdbConnection,
    dispatchers: AppDispatchers,
) {
    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    private inner class DerivedSettingsStateFlow : StateFlow<VirtualScreenSettingsState> {
        override val value: VirtualScreenSettingsState get() = internals.state.value.preference
        override val replayCache: List<VirtualScreenSettingsState> get() = listOf(value)
        override suspend fun collect(collector: FlowCollector<VirtualScreenSettingsState>): Nothing {
            internals.state.map { it.preference }.distinctUntilChanged().collect(collector)
            awaitCancellation()
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val policyLock = Mutex()
    private val internals: Stateful<VirtualScreenSettingsInternals> = stateful(
        scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate),
        initial = VirtualScreenSettingsInternals(connection = connection.state.value),
        reduce = { conn -> copy(connection = conn) },
        combined = connection.state,
    )
    val state: StateFlow<VirtualScreenSettingsState> = DerivedSettingsStateFlow()

    init {
        scope.launch {
            var synced = AlwaysOnSyncState()
            internals.state.map { current ->
                (current.preference as? VirtualScreenSettingsState.Loaded)?.alwaysOn to current.connection
            }.distinctUntilChanged().collect { [alwaysOn, conn] ->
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
            withTimeout(VIRTUAL_SCREEN_SETTINGS_TIMEOUT_MS.milliseconds) {
                policyLock.withLock {
                    if (state.value is VirtualScreenSettingsState.Loaded) return@withLock
                    val enabled = captureResult("Could not read virtual screen setting.") {
                        settings.isVirtualScreenAlwaysOn()
                    }.flatMap { it }.getOrElse { false }
                    internals.update { copy(preference = VirtualScreenSettingsState.Loaded(alwaysOn = enabled)) }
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
        val token = UUID.randomUUID().toString()
        internals.update { beginAlwaysOnSave(this, token) }
        val current = internals.state.value
        return if (current.saveToken == token) Result.Success(Unit) else Result.Failure(saveStartFailure(current.preference))
    }

    private fun beginAlwaysOnSave(
        state: VirtualScreenSettingsInternals,
        token: String,
    ): VirtualScreenSettingsInternals {
        val current = state.preference
        return if (current is VirtualScreenSettingsState.Loaded && !current.saving) {
            state.copy(preference = current.copy(saving = true), saveToken = token)
        } else {
            state
        }
    }

    private fun saveStartFailure(preference: VirtualScreenSettingsState): String =
        if (preference !is VirtualScreenSettingsState.Loaded) "Virtual screen setting is still loading."
        else "Virtual screen setting is already saving."

    private suspend fun persistAlwaysOn(enabled: Boolean): Result<Unit, String> = try {
        val written = withTimeout(VIRTUAL_SCREEN_SETTINGS_TIMEOUT_MS.milliseconds) {
            policyLock.withLock {
                captureResult("Could not save the virtual screen setting.") {
                    settings.setVirtualScreenAlwaysOn(enabled)
                }.flatMap { it }
            }
        }
        written.map { internals.update { copy(preference = VirtualScreenSettingsState.Loaded(alwaysOn = enabled, saving = false), saveToken = null) } }
    } finally {
        clearSavingState()
    }

    private fun clearSavingState() {
        internals.update {
            val current = preference
            if (current is VirtualScreenSettingsState.Loaded && current.saving) {
                copy(preference = current.copy(saving = false), saveToken = null)
            } else {
                this
            }
        }
    }
}
