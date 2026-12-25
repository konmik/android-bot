package com.zoffl.android.bot.stateful.device

import android.util.Log
import com.zoffl.android.bot.gateway.device.AdbAuthorization
import com.zoffl.android.bot.gateway.device.AdbDiscovery
import com.zoffl.android.bot.gateway.device.AdbEndpoint
import com.zoffl.android.bot.gateway.device.AdbPairingClient
import com.zoffl.android.bot.gateway.device.AdbSettingsStore
import com.zoffl.android.bot.gateway.device.awaitAdbEndpoint
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.Stateful
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.getOrElse
import com.zoffl.android.bot.util.handleFailure
import com.zoffl.android.bot.util.stateful
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class AdbSetupState(
    val enabled: Boolean = false,
    val setupGeneration: Long = 0,
    val started: Boolean = false,
)

class AndroidAdbSetup(
    private val connection: AdbConnection,
    private val settings: AdbSettingsStore,
    private val pairingClient: AdbPairingClient,
    private val discovery: AdbDiscovery,
    dispatchers: AppDispatchers,
) {
    private val scope = CoroutineScope(Job() + dispatchers.io)
    private val setupLock = Mutex()
    private val startLock = Mutex()
    private val stateful: Stateful<AdbSetupState> = stateful(
        scope = CoroutineScope(SupervisorJob() + dispatchers.mainImmediate),
        initial = AdbSetupState(),
        reduce = { this },
        combined = emptyFlow<Unit>(),
    )
    val state: StateFlow<AdbSetupState> = stateful.state
    @Volatile private var activeSetup: Job? = null

    init {
        scope.launch {
            captureResult("Auto-discovery stopped.") {
                combine(state, connection.state) { setup, transport ->
                    if (setup.started && setup.enabled && transport !is AdbConnectionState.Connected) setup.setupGeneration else null
                }.distinctUntilChanged().collectLatest { generation ->
                    if (generation != null) runAutoDiscovery(generation)
                }
            }.handleFailure { Log.w("AndroidAdbSetup", it) }
        }
    }

    suspend fun start(): Boolean = startLock.withLock {
        val current = state.value
        if (current.started) return@withLock current.enabled
        val enabled = settings.isAutoConnectEnabled().getOrElse { false }
        stateful.update { copy(enabled = enabled, started = true) }
        enabled
    }

    suspend fun enableAutoConnect(generation: Long? = null): Result<Unit, String> = startLock.withLock {
        if (!state.value.started) return@withLock Result.Failure("Device control has not started.")
        val target = generation ?: state.value.setupGeneration
        if (target != state.value.setupGeneration) return@withLock Result.Success(Unit)
        settings.setAutoConnectEnabled(true).handleFailure { return@withLock Result.Failure(it) }
        stateful.update { if (setupGeneration == target) copy(enabled = true) else this }
        Result.Success(Unit)
    }

    suspend fun awaitConnection(): Result<Unit, String> {
        if (!state.value.started) return Result.Failure("Device control has not started.")
        return combine(state, connection.state) { setup, transport ->
            when {
                transport is AdbConnectionState.Connected -> Result.Success(Unit)
                transport.authorization == AdbAuthorization.PairingRequired -> Result.Failure("Pair with Android debugging in Settings to use device control.")
                !setup.enabled -> Result.Failure("Connect Android debugging in Settings to use device control.")
                else -> null
            }
        }.filterNotNull().first()
    }

    private suspend fun runAutoDiscovery(generation: Long) {
        var discoveryDelayMillis = 1_000L
        while (runAutoDiscoveryAttempt(generation)) {
            delay(discoveryDelayMillis.milliseconds)
            discoveryDelayMillis = (discoveryDelayMillis * 2).coerceAtMost(30_000L)
        }
    }

    private suspend fun runAutoDiscoveryAttempt(generation: Long): Boolean {
        if (!isGenerationActive(generation)) return false
        currentCoroutineContext().ensureActive()
        return continueAutoDiscovery(generation)
    }

    private suspend fun continueAutoDiscovery(generation: Long): Boolean {
        if (isConnectedOrRestored(generation)) return false
        collectDiscoveredEndpoints(generation)
        return shouldContinueAutoConnect(generation)
    }

    private suspend fun isConnectedOrRestored(generation: Long): Boolean {
        val status = connection.state.first { it !is AdbConnectionState.Connecting }
        if (status is AdbConnectionState.Connected) return true
        return tryRestoreHelper(generation)
    }

    private fun isGenerationActive(generation: Long): Boolean =
        state.value.enabled && state.value.setupGeneration == generation

    private fun shouldContinueAutoConnect(generation: Long): Boolean =
        connection.state.value !is AdbConnectionState.Connected && isGenerationActive(generation)

    private suspend fun tryRestoreHelper(generation: Long): Boolean {
        val restored = setupLock.withLock {
            if (!isGenerationActive(generation)) return true
            connection.restartHelper()
        }
        return restored is Result.Success
    }

    private suspend fun collectDiscoveredEndpoints(generation: Long) {
        discovery.endpoints("_adb-tls-connect._tcp.")
            .combine(connection.state.map { it is AdbConnectionState.Connected }.distinctUntilChanged()) { result, connected -> result to connected }
            .takeWhile { (result, connected) -> result is Result.Success && !connected }
            .collectLatest { (result, _) -> connectDiscoveredEndpoints(result, generation) }
    }

    private suspend fun connectDiscoveredEndpoints(result: Result<List<AdbEndpoint>, String>, generation: Long) {
        val endpoints = result.getOrElse { return }
        if (endpoints.isEmpty()) return
        var delayMillis = 1_000L
        while (shouldContinueAutoConnect(generation)) {
            if (tryConnectEndpoints(endpoints, generation)) return
            delay(delayMillis.milliseconds)
            delayMillis = (delayMillis * 2).coerceAtMost(30_000L)
        }
    }

    private suspend fun tryConnectEndpoints(endpoints: List<AdbEndpoint>, generation: Long): Boolean {
        for (endpoint in endpoints) {
            if (tryConnectEndpoint(endpoint, generation)) return true
        }
        return false
    }

    private suspend fun tryConnectEndpoint(endpoint: AdbEndpoint, generation: Long): Boolean = try {
        val connected = connectEndpointLocked(endpoint, generation)
        isEndpointConnected(connected)
    } catch (_: TimeoutCancellationException) {
        currentCoroutineContext().ensureActive()
        false
    }

    private suspend fun connectEndpointLocked(endpoint: AdbEndpoint, generation: Long): Result<Unit, String> =
        setupLock.withLock { connectIfAutoConnectActive(endpoint, generation) }

    private suspend fun connectIfAutoConnectActive(endpoint: AdbEndpoint, generation: Long): Result<Unit, String> =
        if (!shouldContinueAutoConnect(generation)) Result.Success(Unit) else connection.connect(endpoint.port)

    private fun isEndpointConnected(connected: Result<Unit, String>): Boolean =
        if (connected is Result.Success) isTransportConnected() else false

    private fun isTransportConnected(): Boolean =
        connection.state.value is AdbConnectionState.Connected

    suspend fun discoverEndpoint(type: String): Result<AdbEndpoint, String> {
        if (!state.value.started) return Result.Failure("Device control has not started.")
        return discovery.endpoints(type).awaitAdbEndpoint()
    }

    suspend fun pair(pairingPort: Int, code: String): Result<Unit, String> = setupLock.withLock {
        activeSetup = currentCoroutineContext()[Job]
        try {
            if (pairingPort !in 1..65535) return@withLock Result.Failure("Enter a valid pairing port.")
            if (!code.matches(Regex("[0-9]{6}"))) return@withLock Result.Failure("Enter the six-digit pairing code.")
            if (!state.value.started) return@withLock Result.Failure("Device control has not started.")
            pairingClient.pair(pairingPort, code)
        } finally {
            activeSetup = null
        }
    }

    suspend fun connect(port: Int): Result<Unit, String> = setupLock.withLock {
        activeSetup = currentCoroutineContext()[Job]
        try {
            if (port !in 1..65535) return@withLock Result.Failure("Enter a valid connection port.")
            if (!state.value.started) return@withLock Result.Failure("Device control has not started.")
            val generation = state.value.setupGeneration
            connection.connect(port).handleFailure { return@withLock Result.Failure(it) }
            enableAutoConnect(generation)
        } finally {
            activeSetup = null
        }
    }

    suspend fun disconnect(): Result<Unit, String> {
        if (!state.value.started) return Result.Failure("Device control has not started.")
        val saved = startLock.withLock {
            val result = settings.setAutoConnectEnabled(false)
            stateful.update { copy(enabled = false, setupGeneration = setupGeneration + 1) }
            result
        }
        activeSetup?.cancel()
        try {
            connection.disconnectTransport()
        } catch (cancelled: CancellationException) {
            throw cancelled
        }
        setupLock.withLock { connection.disconnectTransport() }
        return saved
    }
}
