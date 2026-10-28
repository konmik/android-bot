package com.zoffl.mybot.device

import android.content.Context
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
import kotlinx.coroutines.flow.collectLatest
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
    private fun identityStore() = identity ?: AdbIdentityStore(requireContext()).also { identity = it }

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

    fun enableAutoConnect(generation: Long = mutableSetupGeneration.value) {
        synchronized(discoveryLock) {
            if (generation != mutableSetupGeneration.value) return
            mutableEnabled.value = true
            requireContext().getSharedPreferences("adb", Context.MODE_PRIVATE).edit { putBoolean("enabled", true) }
            if (AdbConnection.connected.value) {
                discovery?.cancel()
                discovery = null
            } else discoverConnection()
        }
    }

    private class Connected : RuntimeException()

    private fun discoverConnection() = synchronized(discoveryLock) {
        if (!mutableEnabled.value || AdbConnection.connected.value || discovery?.isActive == true) return@synchronized
        val generation = mutableSetupGeneration.value
        discovery = scope.launch {
            try {
                AdbDiscovery.endpoints(requireContext(), "_adb-tls-connect._tcp.").collectLatest { endpoints ->
                    if (AdbConnection.connected.value) throw Connected()
                    var delayMillis = 1_000L
                    while (endpoints.isNotEmpty() && !AdbConnection.connected.value && mutableEnabled.value && generation == mutableSetupGeneration.value) {
                        for ((_, port) in endpoints) {
                            try {
                                setupLock.withLock {
                                    if (AdbConnection.connected.value || !mutableEnabled.value || generation != mutableSetupGeneration.value) return@withLock
                                    AdbConnection.connect(port) { generation == mutableSetupGeneration.value }
                                }
                                if (AdbConnection.connected.value) throw Connected()
                            } catch (error: Connected) { throw error }
                            catch (_: TimeoutCancellationException) { }
                            catch (error: CancellationException) { throw error }
                            catch (_: Exception) { }
                        }
                        delay(delayMillis.milliseconds)
                        delayMillis = (delayMillis * 2).coerceAtMost(30_000L)
                    }
                }
            } catch (_: Connected) { }
            catch (error: CancellationException) { throw error }
            catch (_: Exception) { }
        }
    }

    suspend fun pair(pairingPort: Int, code: String) = setupLock.withLock {
        activeSetup = currentCoroutineContext()[Job]
        try {
            require(pairingPort in 1..65535) { "Enter a valid pairing port." }
            require(code.matches(Regex("[0-9]{6}"))) { "Enter the six-digit pairing code." }
            withContext(Dispatchers.IO) {
                val identity = identityStore().load()
                val pairing = PairingConnectionCtx("127.0.0.1", pairingPort, code.toByteArray(),
                    identity.first, identity.second, "MyBot")
                val field = PairingConnectionCtx::class.java.getDeclaredField("mSslContext").apply { isAccessible = true }
                val sockets = PairingSockets(field.get(pairing) as SSLContext)
                field.set(pairing, sockets.context)
                val job = scope.async {
                    try { pairing.start() } finally { runCatching { pairing.close() }; sockets.close() }
                }
                try {
                    withTimeout(20.seconds) { job.await() }
                } finally {
                    sockets.close()
                    job.cancel()
                }
            }
        } finally { activeSetup = null }
    }

    suspend fun connect(port: Int) = setupLock.withLock {
        activeSetup = currentCoroutineContext()[Job]
        try {
            val generation = mutableSetupGeneration.value
            AdbConnection.connect(port) { generation == mutableSetupGeneration.value }
            enableAutoConnect(generation)
        } finally { activeSetup = null }
    }

    suspend fun disconnect() {
        synchronized(discoveryLock) {
            mutableEnabled.value = false
            mutableSetupGeneration.value += 1
            requireContext().getSharedPreferences("adb", Context.MODE_PRIVATE).edit { putBoolean("enabled", false) }
            discovery?.cancel()
            discovery = null
            activeSetup?.cancel()
            AdbConnection.disconnectTransport(false)
        }
        setupLock.withLock { AdbConnection.disconnectTransport(false) }
    }

    private fun requireContext() = context ?: error("Device control has not started.")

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

        fun close() { runCatching { active.getAndSet(null)?.close() } }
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
