package com.zoffl.android.bot.stateful.device

import com.zoffl.android.bot.gateway.device.AdbAuthorization
import com.zoffl.android.bot.gateway.device.AdbDiscovery
import com.zoffl.android.bot.gateway.device.AdbEndpoint
import com.zoffl.android.bot.gateway.device.AdbSettingsStore
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.handleFailure
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class AdbSetupState(
    val enabled: Boolean = false,
    val setupGeneration: Long = 0,
    val started: Boolean = false,
)

private sealed interface EnableAttempt {
    data object Enabled : EnableAttempt
    data object Cancelled : EnableAttempt
    data class Failed(val error: String) : EnableAttempt
}

class AndroidAdbSetup(
    private val settings: AdbSettingsStore,
    private val connection: AdbConnection,
    private val discovery: AdbDiscovery,
    dispatchers: AppDispatchers,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val operations = Mutex()
    private val mutableState = MutableStateFlow(AdbSetupState())
    val state: StateFlow<AdbSetupState> = mutableState.asStateFlow()

    init {
        scope.launch {
            combine(state, connection.state, ::autoConnectGeneration)
                .distinctUntilChanged()
                .collectLatest { generation ->
                    if (generation != null) runAutoDiscovery()
                }
        }
    }

    suspend fun start(): Boolean = operations.withLock {
        val current = mutableState.value
        if (current.started) return@withLock current.enabled
        val enabled = settings.isAutoConnectEnabled().getOrElse { false }
        mutableState.updateAndGet { state ->
            if (state.started) state else state.copy(enabled = enabled, started = true)
        }.enabled
    }

    suspend fun enableAutoConnect(generation: Long? = null): Result<Unit, String> =
        when (val attempt = enableAutoConnectLocked(generation)) {
            EnableAttempt.Enabled -> Result.Success(Unit)
            EnableAttempt.Cancelled -> Result.Failure("Android debugging setup was cancelled.")
            is EnableAttempt.Failed -> Result.Failure(attempt.error)
        }

    suspend fun connect(port: Int): Result<Unit, String> {
        val generation = beginConnectAttempt(port).getOrElse { return Result.Failure(it) }
        connection.connect(port).handleFailure { return Result.Failure(it) }
        return finalizeConnect(generation)
    }

    @Suppress("unused")
    suspend fun disconnect(): Result<Unit, String> = operations.withLock {
        val current = mutableState.value
        if (!current.started) return@withLock Result.Failure("Device control has not started.")
        mutableState.update { state ->
            state.copy(enabled = false, setupGeneration = state.setupGeneration + 1)
        }
        val saved = settings.setAutoConnectEnabled(false)
        connection.disconnectTransport()
        saved
    }

    private suspend fun enableAutoConnectLocked(generation: Long?): EnableAttempt = operations.withLock {
        val current = mutableState.value
        if (!current.started) return@withLock EnableAttempt.Failed("Device control has not started.")
        val target = generation ?: current.setupGeneration
        if (target != current.setupGeneration) return@withLock EnableAttempt.Cancelled
        settings.setAutoConnectEnabled(true).handleFailure { return@withLock EnableAttempt.Failed(it) }
        mutableState.update { state -> state.copy(enabled = true) }
        EnableAttempt.Enabled
    }

    private fun beginConnectAttempt(port: Int): Result<Long, String> {
        if (port !in 1..65535) return Result.Failure("Enter a valid connection port.")
        val current = mutableState.value
        if (!current.started) return Result.Failure("Device control has not started.")
        return Result.Success(current.setupGeneration)
    }

    private suspend fun finalizeConnect(generation: Long): Result<Unit, String> {
        val result = enableAutoConnect(generation)
        if (result is Result.Failure && mutableState.value.setupGeneration != generation) {
            connection.disconnectTransport()
        }
        return result
    }

    private fun autoConnectGeneration(setup: AdbSetupState, conn: AdbConnectionState): Long? =
        if (setup.started and setup.enabled and (conn !is AdbConnectionState.Connected)) {
            setup.setupGeneration
        } else {
            null
        }

    private suspend fun runAutoDiscovery() {
        var discoveryDelayMillis = 1_000L
        while (true) {
            currentCoroutineContext().ensureActive()
            if (captureResult("Auto-discovery attempt failed.") { runAutoDiscoveryAttempt() }.getOrElse { false }) return
            delay(discoveryDelayMillis.milliseconds)
            discoveryDelayMillis = (discoveryDelayMillis * 2).coerceAtMost(30_000L)
        }
    }

    private suspend fun runAutoDiscoveryAttempt(): Boolean {
        val status = connection.state.first { it !is AdbConnectionState.Connecting }
        if (status is AdbConnectionState.Connected) return true
        if (connection.reconnectHelper() is Result.Success) return true
        discovery.endpoints("_adb-tls-connect._tcp.")
            .takeWhile { it is Result.Success }
            .collectLatest(::connectDiscoveredEndpoints)
        return false
    }

    private suspend fun connectDiscoveredEndpoints(result: Result<List<AdbEndpoint>, String>) {
        val endpoints = result.getOrElse { return }
        if (endpoints.isEmpty()) return
        var delayMillis = 1_000L
        while (true) {
            currentCoroutineContext().ensureActive()
            if (tryConnectEndpoints(endpoints)) return
            delay(delayMillis.milliseconds)
            delayMillis = (delayMillis * 2).coerceAtMost(30_000L)
        }
    }

    suspend fun awaitConnection(): Result<Unit, String> {
        if (!state.value.started) return Result.Failure("Device control has not started.")
        return combine(state, connection.state, ::connectionWaitResult)
            .mapNotNull { it }
            .first()
    }

    private suspend fun tryConnectEndpoints(endpoints: List<AdbEndpoint>): Boolean =
        endpoints.any { connection.connect(it.port) is Result.Success }
}

private fun connectionWaitResult(setup: AdbSetupState, connection: AdbConnectionState): Result<Unit, String>? = when {
    connection is AdbConnectionState.Connected -> Result.Success(Unit)
    connection.authorization == AdbAuthorization.PairingRequired ->
        Result.Failure("Pair with Android debugging in Settings to use device control.")
    !setup.enabled -> Result.Failure("Connect Android debugging in Settings to use device control.")
    else -> null
}
