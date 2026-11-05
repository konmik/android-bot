package com.zoffl.mybot

import androidx.test.filters.LargeTest
import com.zoffl.mybot.util.assertSuccess
import java.net.InetAddress
import java.net.ServerSocket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import kotlin.time.Duration.Companion.seconds

@LargeTest
class AdbConnectionCancellationTest {
    @get:Rule
    val helperCoverage = HiddenHelperCoverageRule()

    @Test
    fun cancellingAStalledAdbHandshakeClosesTheSocketAndReleasesSetup() = runBlocking {
        testAdbSetup().start(helperCoverage.context)
        helperCoverage.disconnect().assertSuccess()
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { listener ->
            listener.soTimeout = 5_000
            val setup = async(Dispatchers.IO) { testAdbSetup().connect(listener.localPort) }
            try {
                withContext(Dispatchers.IO) {
                    listener.accept().use { peer ->
                        peer.soTimeout = 2_000
                        val input = peer.getInputStream()
                        val buffer = ByteArray(4096)
                        val first = input.read(buffer)
                        assertTrue("The ADB client must begin its handshake before cancellation.", first > 0)
                        withTimeout(2.seconds) { setup.cancelAndJoin() }
                        assertTrue(setup.isCancelled)
                        var received = first
                        var count = input.read(buffer)
                        while (count > 0) {
                            received += count
                            assertTrue("A cancelled ADB connection must stop sending data.", received <= 65_536)
                            count = input.read(buffer)
                        }
                        assertEquals("Cancellation must close the peer connection.", -1, count)
                    }
                }
                assertFalse(testAdbConnection().state.value.connected)
                assertFalse(testAdbSetup().state.value.enabled)
                withTimeout(2.seconds) { helperCoverage.disconnect().assertSuccess() }
            } finally {
                setup.cancelAndJoin()
            }
        }
    }
}
