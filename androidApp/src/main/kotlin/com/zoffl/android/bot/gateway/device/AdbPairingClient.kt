package com.zoffl.android.bot.gateway.device

import com.zoffl.android.bot.BuildConfig
import com.zoffl.android.bot.util.AppDispatchers
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.util.captureResult
import com.zoffl.android.bot.util.getOrElse
import io.github.muntashirakon.adb.PairingConnectionCtx
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.Certificate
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

class AdbPairingClient(
    private val identityStore: AdbIdentityStore,
    private val dispatchers: AppDispatchers,
) {
    private val closeScope = CoroutineScope(SupervisorJob() + dispatchers.io)

    suspend fun pair(pairingPort: Int, code: String): Result<Unit, String> = try {
        withContext(dispatchers.io) { runPairing(pairingPort, code) }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Result.Failure(error.message ?: "Android debugging pairing failed.")
    }

    private suspend fun runPairing(pairingPort: Int, code: String): Result<Unit, String> {
        val keys = identityStore.load().getOrElse { return Result.Failure(it) }
        val sockets = CopyOnWriteArrayList<Socket>()
        var pairing: PairingConnectionCtx? = null
        return try {
            withTimeout(20.seconds) {
                val ctx = createPairingContext(pairingPort, code, keys, sockets)
                pairing = ctx
                startPairingContext(ctx)
            }
        } catch (_: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Result.Failure("Android debugging pairing timed out.")
        } finally {
            closePairingResources(sockets, pairing)
        }
    }

    private fun createPairingContext(
        pairingPort: Int,
        code: String,
        keys: Pair<PrivateKey, Certificate>,
        sockets: CopyOnWriteArrayList<Socket>,
    ): PairingConnectionCtx {
        val ctx = PairingConnectionCtx("127.0.0.1", pairingPort, code.toByteArray(), keys.first, keys.second, BuildConfig.APP_NAME)
        val field = PairingConnectionCtx::class.java.getDeclaredField("mSslContext").apply { isAccessible = true }
        field.set(ctx, pairingTlsContext(field.get(ctx) as SSLContext, sockets))
        return ctx
    }

    private suspend fun startPairingContext(ctx: PairingConnectionCtx): Result<Unit, String> {
        val done = Channel<Result<Unit, String>>(1)
        val worker = closeScope.launch {
            done.trySend(captureResult(::pairingFailureMessage) { ctx.start() })
        }
        return try {
            done.receive()
        } finally {
            worker.cancel()
            done.close()
        }
    }

    private fun pairingFailureMessage(error: Exception): String =
        error.message ?: "Android debugging pairing failed."

    private fun closePairingResources(sockets: CopyOnWriteArrayList<Socket>, ctx: PairingConnectionCtx?) {
        closeTrackedSockets(sockets)
        closePairingContext(ctx)
    }

    private fun closeTrackedSockets(sockets: CopyOnWriteArrayList<Socket>) {
        for (socket in sockets) {
            captureResult({}) { socket.close() }
        }
    }

    private fun closePairingContext(ctx: PairingConnectionCtx?) {
        if (ctx != null) captureResult({}) { ctx.close() }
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
            trackIfClosed(socket, close)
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
                cleanupFailedWrap(succeeded, wrapped, socket, close)
            }
        }

        private fun trackIfClosed(socket: Socket, close: Boolean) {
            if (close) tracked.add(socket)
        }

        private fun cleanupFailedWrap(succeeded: Boolean, wrapped: Socket?, socket: Socket, close: Boolean) {
            if (!succeeded) closeFailedSockets(wrapped, socket, close)
        }

        private fun closeFailedSockets(wrapped: Socket?, socket: Socket, close: Boolean) {
            closeIfPresent(wrapped)
            closeIfRequested(socket, close)
        }

        private fun closeIfPresent(socket: Socket?) {
            if (socket != null) closeQuietly(socket)
        }

        private fun closeIfRequested(socket: Socket, close: Boolean) {
            if (close) closeQuietly(socket)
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
