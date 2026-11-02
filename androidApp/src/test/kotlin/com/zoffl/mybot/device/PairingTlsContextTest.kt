package com.zoffl.mybot.device

import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.SecureRandom
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlinx.coroutines.Job
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import com.zoffl.mybot.gateway.device.pairingTlsContext

class PairingTlsContextTest {
    @Test
    fun initializationAfterWrappingCreatesASocketWithTheDelegateConfiguration() {
        val original = SSLContext.getInstance("TLS")
        val owner = Job()
        val context = pairingTlsContext(original, owner)
        try {
            assertThrows(IllegalStateException::class.java) { context.socketFactory }
            context.init(null, null, SecureRandom())
            context.socketFactory.createSocket().use { socket ->
                assertArrayEquals(original.defaultSSLParameters.cipherSuites,
                    (socket as SSLSocket).enabledCipherSuites)
                assertFalse(socket.isClosed)
                owner.complete()
                assertTrue(socket.isClosed)
            }
        } finally { owner.cancel() }
    }

    @Test
    fun completingThePairingOperationClosesItsTlsSocketAndUnderlyingConnection() {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { peer ->
            Socket(peer.inetAddress, peer.localPort).use { raw ->
                val owner = Job()
                try {
                    val context = pairingTlsContext(SSLContext.getDefault(), owner)
                    context.socketFactory.createSocket(raw, peer.inetAddress.hostAddress, peer.localPort, true).use { tls ->
                        assertTrue(tls.isConnected)
                        assertEquals(15_000, tls.soTimeout)
                        assertFalse(raw.isClosed)
                        owner.complete()
                        assertTrue(tls.isClosed)
                        assertTrue(raw.isClosed)
                    }
                } finally { owner.cancel() }
            }
        }
    }

    @Test
    fun cancellingThePairingOperationClosesItsConnection() {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { peer ->
            Socket(peer.inetAddress, peer.localPort).use { raw ->
                val owner = Job()
                try {
                    val tls = pairingTlsContext(SSLContext.getDefault(), owner).socketFactory
                        .createSocket(raw, peer.inetAddress.hostAddress, peer.localPort, true)
                    owner.cancel()
                    assertTrue(tls.isClosed)
                    assertTrue(raw.isClosed)
                } finally { owner.cancel() }
            }
        }
    }

    @Test
    fun anAlreadyCompletedOperationCannotAcquireALiveConnection() {
        val owner = Job().apply { complete() }
        val raw = Socket()
        assertThrows(IOException::class.java) {
            pairingTlsContext(SSLContext.getDefault(), owner).socketFactory.createSocket(raw, "localhost", 1, true)
        }
        assertTrue(raw.isClosed)
    }

    @Test
    fun aSocketReturnedAfterCancellationIsClosedImmediately() {
        val owner = Job()
        val raw = Socket()
        val tls = SSLContext.getDefault().socketFactory.createSocket()
        val factory = replacingFactory {
            owner.cancel()
            tls
        }
        try {
            assertThrows(IOException::class.java) {
                pairingTlsContext(contextWith(factory), owner).socketFactory
                    .createSocket(raw, "localhost", 1, true)
            }
            assertTrue(raw.isClosed)
            assertTrue(tls.isClosed)
        } finally { tls.close(); raw.close(); owner.cancel() }
    }

    @Test
    fun factoryFailureClosesTheRawConnectionAndKeepsTheNativeFailure() {
        val failure = IOException("TLS wrapping failed")
        val owner = Job()
        val raw = Socket()
        try {
            val context = pairingTlsContext(contextWith(replacingFactory { throw failure }), owner)
            assertSame(failure, assertThrows(IOException::class.java) {
                context.socketFactory.createSocket(raw, "localhost", 1, true)
            })
            assertTrue(raw.isClosed)
            assertTrue(owner.isActive)
        } finally { raw.close(); owner.cancel() }
    }

    @Test
    fun completingTheOperationPreservesABorrowedConnection() {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { peer ->
            Socket(peer.inetAddress, peer.localPort).use { raw ->
                val owner = Job()
                try {
                    val tls = pairingTlsContext(SSLContext.getDefault(), owner).socketFactory
                        .createSocket(raw, peer.inetAddress.hostAddress, peer.localPort, false)
                    tls.soTimeout = 1_000
                    owner.complete()
                    val failure = assertThrows(IOException::class.java) { tls.outputStream.write(7) }
                    assertFalse(failure is SocketTimeoutException)
                    assertFalse(raw.isClosed)
                    raw.outputStream.write(42)
                    peer.accept().use { accepted ->
                        accepted.soTimeout = 1_000
                        assertEquals(42, accepted.inputStream.read())
                    }
                } finally { owner.cancel() }
            }
        }
    }

    @Test
    fun wrappingFailureDoesNotConsumeABorrowedConnection() {
        val failure = IOException("TLS wrapping failed")
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { peer ->
            Socket(peer.inetAddress, peer.localPort).use { raw ->
                val owner = Job()
                try {
                    val factory = pairingTlsContext(contextWith(replacingFactory { throw failure }), owner).socketFactory
                    assertSame(failure, assertThrows(IOException::class.java) {
                        factory.createSocket(raw, peer.inetAddress.hostAddress, peer.localPort, false)
                    })
                    owner.complete()
                    assertFalse(raw.isClosed)
                    raw.outputStream.write(42)
                    peer.accept().use { accepted ->
                        accepted.soTimeout = 1_000
                        assertEquals(42, accepted.inputStream.read())
                    }
                } finally { owner.cancel() }
            }
        }
    }

    @Test
    fun nativeCloseFailuresDoNotFailCompletionOrReplaceTheWrappingFailure() {
        val failure = IOException("TLS wrapping failed")
        val owner = Job()
        val raw = spyk(Socket()) {
            every { close() } answers { callOriginal(); throw IOException("Close failed") }
        }
        val factory = replacingFactory {
            assertTrue(owner.complete())
            throw failure
        }
        assertSame(failure, assertThrows(IOException::class.java) {
            pairingTlsContext(contextWith(factory), owner).socketFactory
                .createSocket(raw, "localhost", 1, true)
        })
        assertTrue(owner.isCompleted)
        assertTrue(raw.isClosed)
    }

    private fun replacingFactory(wrap: () -> Socket): SSLSocketFactory = mockk {
        every { createSocket(any<Socket>(), any<String>(), any<Int>(), any<Boolean>()) } answers { wrap() }
    }

    private fun contextWith(factory: SSLSocketFactory): SSLContext {
        val original = SSLContext.getDefault()
        return mockk {
            every { socketFactory } returns factory
            every { provider } returns original.provider
            every { protocol } returns original.protocol
        }
    }
}
