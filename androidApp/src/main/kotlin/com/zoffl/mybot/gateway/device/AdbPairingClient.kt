package com.zoffl.mybot.gateway.device

import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.captureResult
import com.zoffl.mybot.util.getOrElse
import io.github.muntashirakon.adb.PairingConnectionCtx
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLContextSpi
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLServerSocketFactory
import javax.net.ssl.SSLSessionContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

class AdbPairingClient(
    private val identityStore: AdbIdentityStore,
    private val ioDispatcher: CoroutineDispatcher,
) {
    suspend fun pair(pairingPort: Int, code: String): Result<Unit, String> = try {
        withContext(ioDispatcher) {
            val keys = identityStore.load().getOrElse { return@withContext Result.Failure(it) }
            val sockets = CopyOnWriteArrayList<Socket>()
            var pairing: PairingConnectionCtx? = null
            try {
                withTimeout(20.seconds) {
                    val ctx = PairingConnectionCtx("127.0.0.1", pairingPort, code.toByteArray(), keys.first, keys.second, "MyBot")
                    pairing = ctx
                    val field = PairingConnectionCtx::class.java.getDeclaredField("mSslContext").apply { isAccessible = true }
                    field.set(ctx, pairingTlsContext(field.get(ctx) as SSLContext, sockets))
                    val hook = currentCoroutineContext()[Job]?.invokeOnCompletion {
                        sockets.forEach { captureResult({}) { it.close() } }
                        captureResult({}) { ctx.close() }
                    }
                    try { ctx.start() } finally { hook?.dispose() }
                }
                Result.Success(Unit)
            } catch (_: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                Result.Failure("Android debugging pairing timed out.")
            } finally {
                sockets.forEach { captureResult({}) { it.close() } }
                pairing?.let { captureResult({}) { it.close() } }
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Result.Failure(error.message ?: "Android debugging pairing failed.")
    }

    private fun pairingTlsContext(delegate: SSLContext, sockets: CopyOnWriteArrayList<Socket>): SSLContext =
        object : SSLContext(object : SSLContextSpi() {
            override fun engineInit(keys: Array<out KeyManager>?, trusts: Array<out TrustManager>?, random: SecureRandom?) = delegate.init(keys, trusts, random)
            override fun engineGetSocketFactory(): SSLSocketFactory = PairingSockets(delegate.socketFactory, sockets)
            override fun engineGetServerSocketFactory(): SSLServerSocketFactory = delegate.serverSocketFactory
            override fun engineCreateSSLEngine(): SSLEngine = delegate.createSSLEngine()
            override fun engineCreateSSLEngine(host: String?, port: Int): SSLEngine = delegate.createSSLEngine(host, port)
            override fun engineGetServerSessionContext(): SSLSessionContext = delegate.serverSessionContext
            override fun engineGetClientSessionContext(): SSLSessionContext = delegate.clientSessionContext
            override fun engineGetDefaultSSLParameters(): SSLParameters = delegate.defaultSSLParameters
            override fun engineGetSupportedSSLParameters(): SSLParameters = delegate.supportedSSLParameters
        }, delegate.provider, delegate.protocol) {}

    private class PairingSockets(
        private val factory: SSLSocketFactory,
        private val tracked: CopyOnWriteArrayList<Socket>,
    ) : SSLSocketFactory() {
        override fun getDefaultCipherSuites(): Array<String> = factory.defaultCipherSuites
        override fun getSupportedCipherSuites(): Array<String> = factory.supportedCipherSuites

        override fun createSocket(socket: Socket, host: String, port: Int, close: Boolean): Socket {
            if (close) tracked.add(socket)
            var wrapped: Socket? = null
            var succeeded = false
            return try {
                socket.soTimeout = 15_000
                wrapped = factory.createSocket(socket, host, port, close)
                tracked.add(wrapped)
                wrapped.soTimeout = 15_000
                succeeded = true
                wrapped
            } finally {
                if (!succeeded) {
                    wrapped?.let(::closeQuietly)
                    if (close) closeQuietly(socket)
                }
            }
        }

        override fun createSocket(): Socket = factory.createSocket().also(tracked::add)
        override fun createSocket(host: String, port: Int): Socket = factory.createSocket(host, port).also(tracked::add)
        override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket =
            factory.createSocket(host, port, local, localPort).also(tracked::add)
        override fun createSocket(host: InetAddress, port: Int): Socket = factory.createSocket(host, port).also(tracked::add)
        override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket =
            factory.createSocket(host, port, local, localPort).also(tracked::add)

        private fun closeQuietly(socket: Socket) {
            try { socket.close() } catch (_: IOException) { }
        }
    }
}
