package com.zoffl.android.bot

import com.zoffl.android.bot.fixtures.mockDispatchers
import android.os.Build
import androidx.test.filters.LargeTest
import androidx.test.platform.app.InstrumentationRegistry
import com.zoffl.android.bot.gateway.device.AdbIdentityStore
import com.zoffl.android.bot.gateway.device.AdbTransport
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.device.AdbConnection
import com.zoffl.android.bot.stateful.device.AdbConnectionState
import java.net.InetAddress
import java.net.ServerSocket
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import com.zoffl.android.bot.stateful.device.generation

@LargeTest
class AdbConnectionLifecycleTest {
    @get:Rule
    val helperCoverage = HiddenHelperCoverageRule()

    @Test
    fun cancellingConnectionClosesTheUnresponsiveAdbSocket() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext
        if (Build.VERSION.SDK_INT >= 37) {
            instrumentation.uiAutomation.grantRuntimePermission(app.packageName, "android.permission.ACCESS_LOCAL_NETWORK")
        }
        val connection = AdbConnection(AdbTransport(app, AdbIdentityStore(app, mockDispatchers(Dispatchers.IO)), mockDispatchers(Dispatchers.IO)), mockDispatchers(Dispatchers.IO))
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val accepted = CompletableDeferred<Unit>()
            val peer = async(Dispatchers.IO) {
                server.accept().use { socket ->
                    socket.soTimeout = 5_000
                    accepted.complete(Unit)
                    val input = socket.getInputStream()
                    val buffer = ByteArray(4096)
                    while (input.read(buffer) != -1) { }
                }
            }
            val connecting = async(Dispatchers.IO) { connection.connect(server.localPort) }
            try {
                withTimeout(10_000) { accepted.await() }
                withTimeout(5_000) { connecting.cancelAndJoin() }
                assertTrue(connecting.isCancelled)
                withTimeout(5_000) { peer.await() }
                assertFalse(connection.state.value is AdbConnectionState.Connected)
            } finally {
                connecting.cancel()
                peer.cancel()
                connection.disconnectTransport()
            }
        }
    }

    @Test
    fun retainedAdbRestartsTheHelperAndIgnoresStaleCleanup() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext
        val automation = instrumentation.uiAutomation
        val port = InstrumentationRegistry.getArguments().getString("adbPort", "5555").toInt()
        if (Build.VERSION.SDK_INT >= 37) {
            automation.grantRuntimePermission(app.packageName, "android.permission.ACCESS_LOCAL_NETWORK")
        }
        val connection = testAdbConnection()
        val transport = testAdbTransport()
        testAdbSetup().start()
        helperCoverage.connect(port, automation).assertSuccess()
        try {
            assertTrue(connection.state.value is AdbConnectionState.Connected)
            val firstGeneration = connection.state.value.generation
            withTimeout(10_000) {
                coroutineScope {
                    (1..8).map { index -> async { transport.clearTarget("owner-$index").assertSuccess() } }.awaitAll()
                }
            }

            helperCoverage.disconnect().assertSuccess()
            assertFalse(connection.state.value is AdbConnectionState.Connected)
            assertEquals("adb_disconnected", transport.clearTarget("owner").assertFailure().code)

            connection.reconnectHelper().assertSuccess()
            helperCoverage.attachAfterReconnect()
            val replacement = connection.state.value
            assertTrue(replacement is AdbConnectionState.Connected)
            assertTrue(replacement.generation > firstGeneration)

            connection.disconnectTransport(expectedGeneration = firstGeneration)
            assertEquals(replacement, connection.state.value)
            withTimeout(10_000) { transport.clearTarget("owner").assertSuccess() }
        } finally {
            helperCoverage.disconnect().assertSuccess()
        }
        assertFalse(connection.state.value is AdbConnectionState.Connected)
    }
}
