package com.zoffl.android.bot.stateful.device

import com.zoffl.android.bot.gateway.device.AdbSettingsStore
import com.zoffl.android.bot.gateway.device.AdbTransport
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.flatMap
import com.zoffl.android.bot.util.getOrElse
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private const val VIRTUAL_SCREEN_SETTINGS_TIMEOUT_MS = 30_000L

sealed interface VirtualScreenSettingsState {
    data object Unloaded : VirtualScreenSettingsState
    data class Loaded(val alwaysOn: Boolean) : VirtualScreenSettingsState
}

private data class PolicySyncTarget(
    val generation: Long,
    val alwaysOn: Boolean,
)

class VirtualScreenSettings(
    private val settings: AdbSettingsStore,
    connection: AdbConnection,
    private val transport: AdbTransport,
    private val dispatchers: AppDispatchers,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val saving = AtomicBoolean(false)
    private val mutableState = MutableStateFlow<VirtualScreenSettingsState>(VirtualScreenSettingsState.Unloaded)
    val state: StateFlow<VirtualScreenSettingsState> = mutableState.asStateFlow()

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            combine(state, connection.state, ::policySyncTarget)
                .distinctUntilChanged()
                .collectLatest { target ->
                    if (target != null) syncPolicyWithRetry(target)
                }
        }
    }

    suspend fun ensureLoaded(): Result<Unit, String> {
        currentCoroutineContext().ensureActive()
        val read = withContext(dispatchers.io) {
            runSettingIo("Could not read virtual screen setting.") { settings.isVirtualScreenAlwaysOn() }
        }
        return applyLoadedReading(read)
    }

    suspend fun setAlwaysOn(enabled: Boolean): Result<Unit, String> {
        currentCoroutineContext().ensureActive()
        if (mutableState.value !is VirtualScreenSettingsState.Loaded) {
            return Result.Failure("Virtual screen setting is still loading.")
        }
        if (!saving.compareAndSet(false, true)) {
            return Result.Failure("Virtual screen setting is already saving.")
        }
        return try {
            withContext(dispatchers.io) { persistAlwaysOn(enabled) }
        } finally {
            saving.set(false)
        }
    }

    private fun applyLoadedReading(read: Result<Boolean, String>): Result<Unit, String> = when (read) {
        is Result.Failure -> read
        is Result.Success -> {
            mutableState.update { current ->
                current as? VirtualScreenSettingsState.Loaded ?: VirtualScreenSettingsState.Loaded(alwaysOn = read.value)
            }
            Result.Success(Unit)
        }
    }

    private suspend fun persistAlwaysOn(enabled: Boolean): Result<Unit, String> {
        val written = runSettingIo("Could not save the virtual screen setting.") {
            settings.setVirtualScreenAlwaysOn(enabled)
        }
        if (written is Result.Success) {
            mutableState.update { current ->
                if (current is VirtualScreenSettingsState.Loaded) VirtualScreenSettingsState.Loaded(alwaysOn = enabled)
                else current
            }
        }
        return written
    }

    private suspend fun <T> runSettingIo(error: String, block: suspend () -> Result<T, String>): Result<T, String> {
        val result = withTimeoutOrNull(VIRTUAL_SCREEN_SETTINGS_TIMEOUT_MS.milliseconds) {
            captureResult(error) { block() }.flatMap { it }
        }
        if (result != null) return result
        currentCoroutineContext().ensureActive()
        return Result.Failure(error)
    }

    private fun policySyncTarget(
        preference: VirtualScreenSettingsState,
        conn: AdbConnectionState,
    ): PolicySyncTarget? {
        if (conn !is AdbConnectionState.Connected) return null
        val loaded = preference as? VirtualScreenSettingsState.Loaded ?: return null
        return PolicySyncTarget(conn.generation, loaded.alwaysOn)
    }

    private suspend fun syncPolicyWithRetry(target: PolicySyncTarget) {
        var retryDelayMillis = 1_000L
        while (true) {
            currentCoroutineContext().ensureActive()
            val sent = captureResult("Virtual screen sync failed.") {
                transport.setVirtualScreenAlwaysOn(target.alwaysOn)
            }.getOrElse { null }
            if (sent is Result.Success) return
            delay(retryDelayMillis.milliseconds)
            retryDelayMillis = (retryDelayMillis * 2).coerceAtMost(30_000L)
        }
    }
}
