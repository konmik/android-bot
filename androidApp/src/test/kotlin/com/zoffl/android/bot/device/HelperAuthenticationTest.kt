package com.zoffl.android.bot.device

import com.zoffl.android.bot.gateway.device.authenticateHelper
import com.zoffl.android.bot.gateway.device.authenticateHelperApp
import com.zoffl.android.bot.gateway.device.helperAuthenticationProof
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import io.mockk.every
import io.mockk.mockk
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.Socket
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        authenticateHelperApp(socket(input, output), secret, StandardTestDispatcher(testScheduler)).assertSuccess()
        assertArrayEquals(helperAuthenticationProof(secret, "helper"), output.toByteArray())
        assertArrayEquals(request, input.readBytes())
    }

    @Test
    fun theHelperRejectsAReboundListenerThatEchoesItsProof() = runTest {
        for (proof in listOf(helperAuthenticationProof(secret, "helper"), ByteArray(32), ByteArray(0))) {
            val output = ByteArrayOutputStream()
            authenticateHelperApp(socket(ByteArrayInputStream(proof), output), secret, StandardTestDispatcher(testScheduler)).assertFailure()
            assertArrayEquals(helperAuthenticationProof(secret, "helper"), output.toByteArray())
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
