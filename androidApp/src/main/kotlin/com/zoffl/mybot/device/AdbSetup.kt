package com.zoffl.mybot.device

import android.content.Context
import com.zoffl.mybot.result.handleFailure
import com.zoffl.mybot.result.Result
import com.zoffl.mybot.result.captureResult
import com.zoffl.mybot.result.getOrElse
import android.annotation.SuppressLint
import androidx.core.content.edit
import io.github.muntashirakon.adb.PairingConnectionCtx
import java.net.InetAddress
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLContextSpi
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLServerSocketFactory
import javax.net.ssl.SSLSessionContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

@SuppressLint("StaticFieldLeak")
object AdbSetup {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val setupLock = Mutex()
    private val discoveryLock = Any()
    private val mutableEnabled = MutableStateFlow(false)
    val enabled = mutableEnabled.asStateFlow()
    private val mutableSetupGeneration = MutableStateFlow(0L)
    val setupGeneration = mutableSetupGeneration.asStateFlow()
    @Volatile private var context: Context? = null
    @Volatile private var discovery: Job? = null
    @Volatile private var activeSetup: Job? = null
    private var identity: AdbIdentityStore? = null
    private fun identityStore(): Result<AdbIdentityStore, String> {
        val app = requireContext().getOrElse { return Result.Failure(it) }
        return Result.Success(identity ?: AdbIdentityStore(app).also { identity = it })
    }

    init {
        AdbConnection.onReconnect = {
            scope.launch {
                discovery?.join()
                discoverConnection()
            }
        }
    }

    @Synchronized
    fun start(context: Context) {
        val started = this.context != null
        this.context = context.applicationContext
        AdbConnection.initialize(context)
        if (started) return
        mutableEnabled.value = context.getSharedPreferences("adb", Context.MODE_PRIVATE).getBoolean("enabled", false)
        discoverConnection()
    }

    fun enableAutoConnect(generation: Long = mutableSetupGeneration.value): Result<Unit, String> {
        val app = requireContext().getOrElse { return Result.Failure(it) }
        return synchronized(discoveryLock) {
            if (generation != mutableSetupGeneration.value) return@synchronized Result.Success(Unit)
            captureResult({ error -> error.message ?: "Could not enable automatic Android debugging." }) {
                app.getSharedPreferences("adb", Context.MODE_PRIVATE).edit { putBoolean("enabled", true) }
            }.handleFailure { return@synchronized Result.Failure(it) }
            mutableEnabled.value = true
            if (AdbConnection.connected.value) {
                discovery?.cancel()
                discovery = null
            } else discoverConnection()
            Result.Success(Unit)
        }
    }

    private fun discoverConnection() = synchronized(discoveryLock) {
        if (!mutableEnabled.value || AdbConnection.connected.value || discovery?.isActive == true) return@synchronized
        val generation = mutableSetupGeneration.value
        val app = requireContext().getOrElse { return@synchronized }
        discovery = scope.launch {
            AdbDiscovery.endpoints(app, "_adb-tls-connect._tcp.")
                .combine(AdbConnection.connected) { result, connected -> result to connected }
                .takeWhile { (result, connected) -> result is Result.Success && !connected }
                .collectLatest { (result, _) ->
                    val endpoints = result.getOrElse { return@collectLatest }
                    var delayMillis = 1_000L
                    while (endpoints.isNotEmpty() && !AdbConnection.connected.value && mutableEnabled.value && generation == mutableSetupGeneration.value) {
                        for ((_, port) in endpoints) {
                            try {
                                val connected = setupLock.withLock {
                                    if (AdbConnection.connected.value || !mutableEnabled.value || generation != mutableSetupGeneration.value) Result.Success(Unit)
                                    else AdbConnection.connect(port) { generation == mutableSetupGeneration.value }
                                }
                                if (connected is Result.Success && AdbConnection.connected.value) return@collectLatest
                            } catch (_: TimeoutCancellationException) {
                                currentCoroutineContext().ensureActive()
                            }
                        }
                        delay(delayMillis.milliseconds)
                        delayMillis = (delayMillis * 2).coerceAtMost(30_000L)
                    }
                }
        }
    }

    suspend fun pair(pairingPort: Int, code: String): Result<Unit, String> = setupLock.withLock {
        activeSetup = currentCoroutineContext()[Job]
        try {
            if (pairingPort !in 1..65535) return@withLock Result.Failure("Enter a valid pairing port.")
            if (!code.matches(Regex("[0-9]{6}"))) return@withLock Result.Failure("Enter the six-digit pairing code.")
            val keys = identityStore().getOrElse { return@withLock Result.Failure(it) }.load().getOrElse { return@withLock Result.Failure(it) }
            withContext(Dispatchers.IO) {
                val pairing = PairingConnectionCtx("127.0.0.1", pairingPort, code.toByteArray(), keys.first, keys.second, "MyBot")
                val field = PairingConnectionCtx::class.java.getDeclaredField("mSslContext").apply { isAccessible = true }
                val sockets = PairingSockets(field.get(pairing) as SSLContext)
                field.set(pairing, sockets.context)
                val job = scope.async {
                    try { pairing.start() }
                    finally {
                        try { pairing.close() } catch (_: Exception) { }
                        sockets.close()
                    }
                }
                try { withTimeout(20.seconds) { job.await() } }
                finally { sockets.close(); job.cancel() }
            }
            Result.Success(Unit)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.Failure(error.message ?: "Android debugging pairing failed.")
        } finally { activeSetup = null }
    }

    suspend fun connect(port: Int): Result<Unit, String> = setupLock.withLock {
        activeSetup = currentCoroutineContext()[Job]
        try {
            val generation = mutableSetupGeneration.value
            AdbConnection.connect(port) { generation == mutableSetupGeneration.value }.handleFailure { return@withLock Result.Failure(it) }
            enableAutoConnect(generation)
        } finally { activeSetup = null }
    }

    suspend fun disconnect(): Result<Unit, String> {
        val app = requireContext().getOrElse { return Result.Failure(it) }
        val saved = synchronized(discoveryLock) {
            mutableEnabled.value = false
            mutableSetupGeneration.value += 1
            discovery?.cancel()
            discovery = null
            activeSetup?.cancel()
            AdbConnection.disconnectTransport(false)
            captureResult({ error -> error.message ?: "Could not disable automatic Android debugging." }) {
                app.getSharedPreferences("adb", Context.MODE_PRIVATE).edit { putBoolean("enabled", false) }
            }
        }
        setupLock.withLock { AdbConnection.disconnectTransport(false) }
        return saved
    }

    private fun requireContext(): Result<Context, String> = context?.let { Result.Success(it) }
        ?: Result.Failure("Device control has not started.")

    private class PairingSockets(delegate: SSLContext) : SSLSocketFactory() {
        private val factory = delegate.socketFactory
        private val active = AtomicReference<Socket?>()
        val context = object : SSLContext(object : SSLContextSpi() {
            override fun engineInit(keys: Array<out KeyManager>?, trusts: Array<out TrustManager>?, random: SecureRandom?) = Unit
            override fun engineGetSocketFactory(): SSLSocketFactory = this@PairingSockets
            override fun engineGetServerSocketFactory(): SSLServerSocketFactory = delegate.serverSocketFactory
            override fun engineCreateSSLEngine(): SSLEngine = delegate.createSSLEngine()
            override fun engineCreateSSLEngine(host: String?, port: Int): SSLEngine = delegate.createSSLEngine(host, port)
            override fun engineGetServerSessionContext(): SSLSessionContext = delegate.serverSessionContext
            override fun engineGetClientSessionContext(): SSLSessionContext = delegate.clientSessionContext
        }, delegate.provider, delegate.protocol) {}

        fun close() { try { active.getAndSet(null)?.close() } catch (_: Exception) { } }
        override fun getDefaultCipherSuites(): Array<String> = factory.defaultCipherSuites
        override fun getSupportedCipherSuites(): Array<String> = factory.supportedCipherSuites
        override fun createSocket(socket: Socket, host: String, port: Int, close: Boolean): Socket {
            active.set(socket)
            socket.soTimeout = 15_000
            return factory.createSocket(socket, host, port, close).also { active.set(it); it.soTimeout = 15_000 }
        }
        override fun createSocket(host: String, port: Int): Socket = factory.createSocket(host, port)
        override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket = factory.createSocket(host, port, local, localPort)
        override fun createSocket(host: InetAddress, port: Int): Socket = factory.createSocket(host, port)
        override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket = factory.createSocket(host, port, local, localPort)
    }
}
