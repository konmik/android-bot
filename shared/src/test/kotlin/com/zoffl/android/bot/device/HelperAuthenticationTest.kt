package com.zoffl.android.bot.device

import com.zoffl.android.bot.gateway.device.authenticateHelper
import com.zoffl.android.bot.gateway.device.authenticateAppAsHelper
import com.zoffl.android.bot.gateway.device.helperAuthenticationProof
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HelperAuthenticationTest {
    private val secret = "0123456789abcdef".repeat(4)

    @Test
    fun theAppAcceptsTheHelperAndLeavesTheReadyEventUnread() = runTest {
        val ready = "{\"event\":\"ready\"}\n".toByteArray()
        val input = ByteArrayInputStream(helperAuthenticationProof(secret, "helper") + ready)
        val output = ByteArrayOutputStream()
        authenticateHelper(socket(input, output), secret, StandardTestDispatcher(testScheduler)).assertSuccess()
        assertArrayEquals(helperAuthenticationProof(secret, "app"), output.toByteArray())
        assertArrayEquals(ready, input.readBytes())
        assertFalse(output.toByteArray().contentEquals(secret.toByteArray()))
    }

    @Test
    fun theAppRejectsWrongTruncatedAndReflectedProofsWithoutReplying() = runTest {
        for (proof in listOf(ByteArray(32), helperAuthenticationProof("different", "helper"),
            helperAuthenticationProof(secret, "app"), helperAuthenticationProof(secret, "helper").copyOf(31))) {
            val output = ByteArrayOutputStream()
            authenticateHelper(socket(ByteArrayInputStream(proof), output), secret, StandardTestDispatcher(testScheduler)).assertFailure()
            assertEquals(0, output.size())
        }
    }

    @Test
    fun theHelperRequiresTheIndependentAppProofBeforeAcceptingCommands() = runTest {
        val request = "{\"operation\":\"ping\"}\n".toByteArray()
        val input = ByteArrayInputStream(helperAuthenticationProof(secret, "app") + request)
        val output = ByteArrayOutputStream()
        authenticateAppAsHelper(socket(input, output), secret, StandardTestDispatcher(testScheduler)).assertSuccess()
        assertArrayEquals(helperAuthenticationProof(secret, "helper"), output.toByteArray())
        assertArrayEquals(request, input.readBytes())
    }

    @Test
    fun theHelperRejectsAReboundListenerThatEchoesItsProof() = runTest {
        for (proof in listOf(helperAuthenticationProof(secret, "helper"), ByteArray(32), ByteArray(0))) {
            val output = ByteArrayOutputStream()
            authenticateAppAsHelper(socket(ByteArrayInputStream(proof), output), secret, StandardTestDispatcher(testScheduler)).assertFailure()
            assertArrayEquals(helperAuthenticationProof(secret, "helper"), output.toByteArray())
        }
    }

    @Test
    fun cancellationClosesSocketDuringAuthenticateHelper() = runBlocking {
        val entered = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val socket = blockingSocket(entered, closed)

        var caught: Throwable? = null
        val job = launch(Dispatchers.Default) {
            try {
                authenticateHelper(socket, secret, Dispatchers.IO)
            } catch (error: Throwable) {
                caught = error
                throw error
            }
        }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        job.cancel()
        job.join()

        assertTrue(caught is CancellationException)
        verify(exactly = 1) { socket.close() }
    }

    @Test
    fun cancellationClosesSocketDuringAuthenticateHelperApp() = runBlocking {
        val entered = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val socket = blockingSocket(entered, closed)

        var caught: Throwable? = null
        val job = launch(Dispatchers.Default) {
            try {
                authenticateAppAsHelper(socket, secret, Dispatchers.IO)
            } catch (error: Throwable) {
                caught = error
                throw error
            }
        }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        job.cancel()
        job.join()

        assertTrue(caught is CancellationException)
        verify(exactly = 1) { socket.close() }
    }

    private fun blockingSocket(entered: CountDownLatch, closed: CountDownLatch): Socket {
        var timeout = 5_000
        val input = mockk<InputStream>()
        every { input.read() } answers {
            entered.countDown()
            closed.await(5, TimeUnit.SECONDS)
            throw IOException("Socket closed")
        }
        return mockk {
            every { getInputStream() } returns input
            every { getOutputStream() } returns ByteArrayOutputStream()
            every { soTimeout } answers { timeout }
            every { soTimeout = any() } answers { timeout = firstArg() }
            every { close() } answers { closed.countDown() }
        }
    }

    private fun socket(input: ByteArrayInputStream, output: ByteArrayOutputStream): Socket {
        var timeout = 5_000
        return mockk {
            every { getInputStream() } returns input
            every { getOutputStream() } returns output
            every { soTimeout } answers { timeout }
            every { soTimeout = any() } answers { timeout = firstArg() }
        }
    }
}
