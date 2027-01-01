package com.zoffl.android.bot.stateful.settings

import com.zoffl.android.bot.analytics.AppAnalytics
import com.zoffl.android.bot.crashlytics.CrashReporter
import com.zoffl.android.bot.gateway.settings.TelemetrySettingsStore
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.flatMap
import com.zoffl.android.bot.util.map
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

private const val TELEMETRY_SETTINGS_TIMEOUT_MS = 30_000L

sealed interface TelemetrySettingsState {
    data object Unloaded : TelemetrySettingsState
    data class Loaded(
        val enabled: Boolean,
        val saving: Boolean = false,
        val error: String? = null,
    ) : TelemetrySettingsState
    data class Failed(val error: String) : TelemetrySettingsState
}

class TelemetrySettings(
    private val store: TelemetrySettingsStore,
    private val analytics: AppAnalytics,
    private val crashReporter: CrashReporter,
    dispatchers: AppDispatchers,
) {
    private val scope = CoroutineScope(Job() + dispatchers.io)
    private val operations = Mutex()
    private val mutableState = MutableStateFlow<TelemetrySettingsState>(TelemetrySettingsState.Unloaded)
    val state: StateFlow<TelemetrySettingsState> = mutableState.asStateFlow()

    suspend fun load(): Result<Unit, String> {
        currentCoroutineContext().ensureActive()
        return runOwned {
            operations.withLock { loadLocked() }
        }
    }

    suspend fun setEnabled(enabled: Boolean): Result<Unit, String> {
        currentCoroutineContext().ensureActive()
        val previous = claimSave()
        if (previous !is TelemetrySettingsState.Loaded) {
            return Result.Failure("Analytics and crash reporting settings are still loading.")
        }
        if (previous.saving) {
            return Result.Failure("Analytics and crash reporting settings are already saving.")
        }
        return runOwned {
            operations.withLock { persistEnabledLocked(enabled) }
        }
    }

    private fun claimSave(): TelemetrySettingsState = mutableState.getAndUpdate { current ->
        if (current is TelemetrySettingsState.Loaded && !current.saving) {
            current.copy(saving = true, error = null)
        } else {
            current
        }
    }

    private suspend fun loadLocked(): Result<Unit, String> {
        val outcome = runSettingIo("Could not load analytics and crash reporting settings.") {
            store.isEnabled().flatMap { enabled -> applyCollection(enabled).map { enabled } }
        }
        publishLoadOutcome(outcome)
        return outcome.map { }
    }

    private fun publishLoadOutcome(outcome: Result<Boolean, String>) {
        mutableState.update { current ->
            when (outcome) {
                is Result.Success -> TelemetrySettingsState.Loaded(enabled = outcome.value)
                is Result.Failure -> current as? TelemetrySettingsState.Loaded ?: TelemetrySettingsState.Failed(outcome.error)
            }
        }
    }

    private suspend fun persistEnabledLocked(enabled: Boolean): Result<Unit, String> {
        val saved = runSettingIo("Could not save analytics and crash reporting settings.") {
            store.setEnabled(enabled)
        }
        if (saved is Result.Failure) {
            publishSaveFailure(saved.error)
            return saved
        }
        val synced = runSettingIo("Could not save analytics and crash reporting settings.") {
            applyCollection(enabled)
        }
        publishSavedState(enabled, synced)
        return synced
    }

    private fun publishSaveFailure(error: String) {
        mutableState.update { current ->
            if (current is TelemetrySettingsState.Loaded) current.copy(saving = false, error = error)
            else current
        }
    }

    private fun publishSavedState(enabled: Boolean, synced: Result<Unit, String>) {
        val error = (synced as? Result.Failure)?.error
        mutableState.update { TelemetrySettingsState.Loaded(enabled = enabled, saving = false, error = error) }
    }

    private suspend fun applyCollection(enabled: Boolean): Result<Unit, String> {
        val analyticsResult = analytics.setCollectionEnabled(enabled)
        val crashResult = crashReporter.setCollectionEnabled(enabled)
        return (analyticsResult as? Result.Failure) ?: crashResult
    }

    private suspend fun runOwned(block: suspend () -> Result<Unit, String>): Result<Unit, String> {
        val result = Channel<Result<Unit, String>>(1)
        scope.launch {
            val outcome = captureResult("Could not update analytics and crash reporting settings.") {
                block()
            }.flatMap { it }
            result.trySend(outcome)
            result.close()
        }
        return result.receive()
    }

    private suspend fun <T> runSettingIo(error: String, block: suspend () -> Result<T, String>): Result<T, String> {
        val result = withTimeoutOrNull(TELEMETRY_SETTINGS_TIMEOUT_MS.milliseconds) {
            captureResult(error) { block() }.flatMap { it }
        }
        if (result != null) return result
        currentCoroutineContext().ensureActive()
        return Result.Failure(error)
    }
}
