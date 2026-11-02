package com.zoffl.mybot.gateway.device

import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.security.SecureRandom
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLContextSpi
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLServerSocketFactory
import javax.net.ssl.SSLSessionContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import kotlinx.coroutines.Job

fun pairingTlsContext(delegate: SSLContext, owner: Job): SSLContext =
    object : SSLContext(object : SSLContextSpi() {
        override fun engineInit(keys: Array<out KeyManager>?, trusts: Array<out TrustManager>?, random: SecureRandom?) = delegate.init(keys, trusts, random)
        override fun engineGetSocketFactory(): SSLSocketFactory = PairingSockets(delegate.socketFactory, owner)
        override fun engineGetServerSocketFactory(): SSLServerSocketFactory = delegate.serverSocketFactory
        override fun engineCreateSSLEngine(): SSLEngine = delegate.createSSLEngine()
        override fun engineCreateSSLEngine(host: String?, port: Int): SSLEngine = delegate.createSSLEngine(host, port)
        override fun engineGetServerSessionContext(): SSLSessionContext = delegate.serverSessionContext
        override fun engineGetClientSessionContext(): SSLSessionContext = delegate.clientSessionContext
        override fun engineGetDefaultSSLParameters(): SSLParameters = delegate.defaultSSLParameters
        override fun engineGetSupportedSSLParameters(): SSLParameters = delegate.supportedSSLParameters
    }, delegate.provider, delegate.protocol) {}

private class PairingSockets(private val factory: SSLSocketFactory, private val owner: Job) : SSLSocketFactory() {
    override fun getDefaultCipherSuites(): Array<String> = factory.defaultCipherSuites
    override fun getSupportedCipherSuites(): Array<String> = factory.supportedCipherSuites

    override fun createSocket(socket: Socket, host: String, port: Int, close: Boolean): Socket {
        val rawCleanup = if (close) owner.invokeOnCompletion { closeSocket(socket) } else null
        var wrapped: Socket? = null
        return try {
            socket.soTimeout = 15_000
            wrapped = factory.createSocket(socket, host, port, close)
            own(wrapped, if (close) socket else null).also {
                it.soTimeout = 15_000
                rawCleanup?.dispose()
            }
        } catch (failure: IOException) {
            wrapped?.let(::closeSocket)
            if (close) closeSocket(socket)
            rawCleanup?.dispose()
            throw failure
        }
    }

    override fun createSocket(): Socket = own(factory.createSocket())
    override fun createSocket(host: String, port: Int): Socket = own(factory.createSocket(host, port))
    override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket = own(factory.createSocket(host, port, local, localPort))
    override fun createSocket(host: InetAddress, port: Int): Socket = own(factory.createSocket(host, port))
    override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket = own(factory.createSocket(host, port, local, localPort))

    private fun own(socket: Socket, underlying: Socket? = null): Socket {
        owner.invokeOnCompletion {
            underlying?.let(::closeSocket)
            closeSocket(socket)
        }
        return socket
    }

    private fun closeSocket(socket: Socket) {
        try { socket.close() } catch (_: IOException) { }
    }
}
