package com.zoffl.mybot.device

import com.zoffl.mybot.stateful.device.AdbInputLeases
import com.zoffl.mybot.gateway.device.AdbTransport
import com.zoffl.mybot.stateful.device.AdbConnection
import com.zoffl.mybot.stateful.device.AdbConnectionState
import com.zoffl.mybot.result.assertFailure
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class AdbConnectionTest {
    @Test
    fun commandsFailWhenNoHelperIsConnected() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val leases = mockk<AdbInputLeases>(relaxed = true)
        val transport = AdbTransport(mockk(), dispatcher)
        val connection = AdbConnection(transport, leases, dispatcher)

        assertEquals(AdbConnectionState(), connection.state.value)
        assertEquals("adb_disconnected", transport.requireConnected().assertFailure().code)
        assertEquals("adb_disconnected", transport.rpc("owner", "ping").assertFailure().code)
        verify(exactly = 0) { leases.begin(any()) }
    }

    @Test
    fun staleCleanupCannotRetireAnotherGeneration() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val connection = AdbConnection(AdbTransport(mockk(), dispatcher), mockk(relaxed = true), dispatcher)
        val initial = connection.state.value

        connection.disconnectTransport(expectedGeneration = initial.generation)
        val retired = connection.state.value
        assertEquals(initial.copy(generation = initial.generation + 1), retired)

        connection.disconnectTransport(expectedGeneration = initial.generation)
        assertEquals(retired, connection.state.value)

        connection.disconnectTransport(expectedGeneration = retired.generation)
        assertEquals(retired.copy(generation = retired.generation + 1), connection.state.value)
    }

    @Test
    fun invalidConnectionDoesNotPublishConnectingOrConnectedState() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val connection = AdbConnection(AdbTransport(mockk(), dispatcher), mockk(relaxed = true), dispatcher)

        connection.connect(0).assertFailure()
        assertEquals(AdbConnectionState(), connection.state.value)
    }
}
