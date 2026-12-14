package com.zoffl.mybot.stateful.device

import android.content.Context
import com.zoffl.mybot.util.handleFailure
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import androidx.core.content.edit
import io.github.muntashirakon.adb.PairingConnectionCtx
import javax.net.ssl.SSLContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import com.zoffl.mybot.gateway.device.AdbAuthorization
import com.zoffl.mybot.gateway.device.AdbDiscovery
import com.zoffl.mybot.gateway.device.awaitAdbEndpoint
import com.zoffl.mybot.gateway.device.AdbIdentityStore
import com.zoffl.mybot.gateway.device.pairingTlsContext

data class AdbSetupState(val enabled: Boolean = false, val setupGeneration: Long = 0)

class AndroidAdbSetup(private val connection: AdbConnection, private val ioDispatcher: CoroutineDispatcher) {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val setupLock = Mutex()
    private val discoveryLock = Any()
    private val mutableState = MutableStateFlow(AdbSetupState())
    val state = mutableState.asStateFlow()
    @Volatile private var context: Context? = null
    @Volatile private var discovery: Job? = null
    @Volatile private var activeSetup: Job? = null

    init {
        scope.launch {
            combine(state, connection.state) { setup, transport -> setup to transport }
                .collect { (setup, transport) ->
                    if (setup.enabled && !transport.connected && !transport.connecting) {
                        discovery?.join()
                        discoverConnection()
                    }
                }
        }
    }

    @Synchronized
    fun start(context: Context) {
        val started = this.context != null
        this.context = context.applicationContext
        if (started) return
        val enabled = context.getSharedPreferences("adb", Context.MODE_PRIVATE).getBoolean("enabled", false)
        mutableState.update { it.copy(enabled = enabled) }
    }

    fun enableAutoConnect(generation: Long = state.value.setupGeneration): Result<Unit, String> {
        val app = requireContext().getOrElse { return Result.Failure(it) }
        return synchronized(discoveryLock) {
            if (generation != mutableState.value.setupGeneration) return@synchronized Result.Success(Unit)
            captureResult({ error -> error.message ?: "Could not enable automatic Android debugging." }) {
                app.getSharedPreferences("adb", Context.MODE_PRIVATE).edit { putBoolean("enabled", true) }
            }.handleFailure { return@synchronized Result.Failure(it) }
            mutableState.update { it.copy(enabled = true) }
            if (connection.state.value.connected) {
                discovery?.cancel()
                discovery = null
            }
            Result.Success(Unit)
        }
    }

    suspend fun awaitConnection(): Result<Unit, String> {
        requireContext().handleFailure { return Result.Failure(it) }
        return combine(state, connection.state) { setup, transport ->
            when {
                transport.connected -> Result.Success(Unit)
                transport.authorization == AdbAuthorization.PairingRequired -> Result.Failure("Pair with Android debugging in Settings to use device control.")
                !setup.enabled -> Result.Failure("Connect Android debugging in Settings to use device control.")
                else -> null
            }
        }.filterNotNull().first()
    }

    private fun discoverConnection() = synchronized(discoveryLock) {
        if (!mutableState.value.enabled || connection.state.value.connected || connection.state.value.connecting || discovery?.isActive == true) return@synchronized
        val generation = mutableState.value.setupGeneration
        val app = requireContext().getOrElse { return@synchronized }
        discovery = scope.launch {
            var discoveryDelayMillis = 1_000L
            while (mutableState.value.enabled && generation == mutableState.value.setupGeneration && !connection.state.value.connected) {
                val restored = setupLock.withLock {
                    if (!mutableState.value.enabled || generation != mutableState.value.setupGeneration) return@launch
                    connection.restartHelper()
                }
                if (restored is Result.Success) return@launch
                AdbDiscovery.endpoints(app, "_adb-tls-connect._tcp.")
                    .combine(connection.state.map { it.connected }.distinctUntilChanged()) { result, connected -> result to connected }
                    .takeWhile { (result, connected) -> result is Result.Success && !connected }
                    .collectLatest { (result, _) ->
                        val endpoints = result.getOrElse { return@collectLatest }
                        var delayMillis = 1_000L
                        while (endpoints.isNotEmpty() && !connection.state.value.connected && mutableState.value.enabled && generation == mutableState.value.setupGeneration) {
                            for ((_, port) in endpoints) {
                                try {
                                    val connected = setupLock.withLock {
                                        if (connection.state.value.connected || !mutableState.value.enabled || generation != mutableState.value.setupGeneration) Result.Success(Unit)
                                        else connection.connect(port)
                                    }
                                    if (connected is Result.Success && connection.state.value.connected) return@collectLatest
                                } catch (_: TimeoutCancellationException) {
                                    currentCoroutineContext().ensureActive()
                                }
                            }
                            delay(delayMillis.milliseconds)
                            delayMillis = (delayMillis * 2).coerceAtMost(30_000L)
                        }
                    }
                if (!mutableState.value.enabled || generation != mutableState.value.setupGeneration || connection.state.value.connected) return@launch
                delay(discoveryDelayMillis.milliseconds)
                discoveryDelayMillis = (discoveryDelayMillis * 2).coerceAtMost(30_000L)
            }
        }
    }

    suspend fun discoverEndpoint(type: String): Result<AdbDiscovery.Endpoint, String> {
        val app = requireContext().getOrElse { return Result.Failure(it) }
        return AdbDiscovery.endpoints(app, type).awaitAdbEndpoint()
    }

    suspend fun pair(pairingPort: Int, code: String): Result<Unit, String> = setupLock.withLock {
        activeSetup = currentCoroutineContext()[Job]
        try {
            if (pairingPort !in 1..65535) return@withLock Result.Failure("Enter a valid pairing port.")
            if (!code.matches(Regex("[0-9]{6}"))) return@withLock Result.Failure("Enter the six-digit pairing code.")
            val app = requireContext().getOrElse { return@withLock Result.Failure(it) }
            withContext(ioDispatcher) {
                val keys = AdbIdentityStore(app).load().getOrElse { return@withContext Result.Failure(it) }
                val pairing = PairingConnectionCtx("127.0.0.1", pairingPort, code.toByteArray(), keys.first, keys.second, "MyBot")
                val field = PairingConnectionCtx::class.java.getDeclaredField("mSslContext").apply { isAccessible = true }
                withTimeout(20.seconds) {
                    field.set(pairing, pairingTlsContext(field.get(pairing) as SSLContext, currentCoroutineContext().job))
                    val worker = scope.async {
                        try { pairing.start() }
                        finally { try { pairing.close() } catch (_: Exception) { } }
                    }
                    try { worker.await() }
                    finally { worker.cancel() }
                }
                Result.Success(Unit)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.Failure(error.message ?: "Android debugging pairing failed.")
        } finally { activeSetup = null }
    }

    suspend fun connect(port: Int): Result<Unit, String> = setupLock.withLock {
        activeSetup = currentCoroutineContext()[Job]
        try {
            if (port !in 1..65535) return@withLock Result.Failure("Enter a valid connection port.")
            requireContext().handleFailure { return@withLock Result.Failure(it) }
            val generation = mutableState.value.setupGeneration
            connection.connect(port).handleFailure { return@withLock Result.Failure(it) }
            enableAutoConnect(generation)
        } finally { activeSetup = null }
    }

    suspend fun disconnect(): Result<Unit, String> {
        val app = requireContext().getOrElse { return Result.Failure(it) }
        val saved = synchronized(discoveryLock) {
            mutableState.update { it.copy(enabled = false, setupGeneration = it.setupGeneration + 1) }
            discovery?.cancel()
            discovery = null
            activeSetup?.cancel()
            connection.disconnectTransport()
            captureResult({ error -> error.message ?: "Could not disable automatic Android debugging." }) {
                app.getSharedPreferences("adb", Context.MODE_PRIVATE).edit { putBoolean("enabled", false) }
            }
        }
        setupLock.withLock { connection.disconnectTransport() }
        return saved
    }

    private fun requireContext(): Result<Context, String> = context?.let { Result.Success(it) }
        ?: Result.Failure("Device control has not started.")

}
