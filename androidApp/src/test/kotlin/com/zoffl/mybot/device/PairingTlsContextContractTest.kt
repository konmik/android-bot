package com.zoffl.mybot.device

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocketFactory
import kotlinx.coroutines.Job
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import com.zoffl.mybot.gateway.device.pairingTlsContext

class PairingTlsContextContractTest {
    @Test
    fun enginesKeepTheDelegateConfigurationAndRequestedPeer() {
        val original = initializedContext()
        val owner = Job()
        try {
            val context = pairingTlsContext(original, owner)
            assertEquals(original.protocol, context.protocol)
            assertSame(original.provider, context.provider)
            val expected = original.createSSLEngine()
            val engine = context.createSSLEngine()
            assertArrayEquals(expected.enabledProtocols, engine.enabledProtocols)
            assertArrayEquals(expected.enabledCipherSuites, engine.enabledCipherSuites)
            assertEquals(expected.useClientMode, engine.useClientMode)
            val peer = context.createSSLEngine("pairing.example", 4321)
            assertEquals("pairing.example", peer.peerHost)
            assertEquals(4321, peer.peerPort)
            assertArrayEquals(original.createSSLEngine("pairing.example", 4321).enabledProtocols, peer.enabledProtocols)
        } finally { owner.cancel() }
    }

    @Test
    fun clientsAndServersShareTheDelegateSessionCaches() {
        val original = initializedContext()
        val owner = Job()
        try {
            val context = pairingTlsContext(original, owner)
            assertSame(original.clientSessionContext, context.clientSessionContext)
            assertSame(original.serverSessionContext, context.serverSessionContext)
        } finally { owner.cancel() }
    }

    @Test
    fun cipherAndProtocolConfigurationAndServerResourcesRemainUnchanged() {
        val original = initializedContext()
        val owner = Job()
        try {
            val context = pairingTlsContext(original, owner)
            assertArrayEquals(original.defaultSSLParameters.cipherSuites, context.defaultSSLParameters.cipherSuites)
            assertArrayEquals(original.defaultSSLParameters.protocols, context.defaultSSLParameters.protocols)
            assertArrayEquals(original.supportedSSLParameters.cipherSuites, context.supportedSSLParameters.cipherSuites)
            assertArrayEquals(original.supportedSSLParameters.protocols, context.supportedSSLParameters.protocols)
            assertArrayEquals(original.socketFactory.defaultCipherSuites, context.socketFactory.defaultCipherSuites)
            assertArrayEquals(original.socketFactory.supportedCipherSuites, context.socketFactory.supportedCipherSuites)
            assertArrayEquals(original.serverSocketFactory.defaultCipherSuites, context.serverSocketFactory.defaultCipherSuites)
            original.serverSocketFactory.createServerSocket().use { expected ->
                context.serverSocketFactory.createServerSocket().use { server ->
                    assertArrayEquals((expected as SSLServerSocket).enabledProtocols, (server as SSLServerSocket).enabledProtocols)
                    assertArrayEquals(expected.enabledCipherSuites, server.enabledCipherSuites)
                    owner.complete()
                    assertFalse(server.isClosed)
                }
            }
        } finally { owner.cancel() }
    }

    @Test
    fun aHostNameConnectionClosesWithItsPairingOperation() = ownedConnection { factory, address, port ->
        factory.createSocket(address.hostAddress, port)
    }

    @Test
    fun aLocallyBoundHostNameConnectionClosesWithItsPairingOperation() = ownedConnection { factory, address, port ->
        factory.createSocket(address.hostAddress, port, address, 0)
    }

    @Test
    fun anAddressConnectionClosesWithItsPairingOperation() = ownedConnection { factory, address, port ->
        factory.createSocket(address, port)
    }

    @Test
    fun aLocallyBoundAddressConnectionClosesWithItsPairingOperation() = ownedConnection { factory, address, port ->
        factory.createSocket(address, port, address, 0)
    }

    private fun ownedConnection(connect: (SSLSocketFactory, InetAddress, Int) -> Socket) {
        val address = InetAddress.getLoopbackAddress()
        ServerSocket(0, 1, address).use { listener ->
            listener.soTimeout = 1_000
            val owner = Job()
            try {
                connect(pairingTlsContext(initializedContext(), owner).socketFactory, address, listener.localPort).use { socket ->
                    listener.accept().use { peer ->
                        assertTrue(socket.isConnected)
                        assertFalse(socket.isClosed)
                        assertEquals(address, socket.localAddress)
                        assertEquals(listener.localPort, socket.port)
                        assertEquals(socket.localPort, peer.port)
                        peer.soTimeout = 1_000
                        owner.complete()
                        assertTrue(socket.isClosed)
                        var received = peer.getInputStream().read()
                        while (received >= 0) received = peer.getInputStream().read()
                        assertEquals(-1, received)
                    }
                }
            } finally { owner.cancel() }
        }
    }

    private fun initializedContext(): SSLContext = SSLContext.getInstance("TLS").apply { init(null, null, null) }
}
