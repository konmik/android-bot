package com.zoffl.mybot.device

import com.zoffl.mybot.gateway.device.AdbInputLeases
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
        val leases = mockk<AdbInputLeases>(relaxed = true)
        val connection = AdbConnection(mockk(), leases, StandardTestDispatcher(testScheduler))

        assertEquals(AdbConnectionState(), connection.state.value)
        assertEquals("adb_disconnected", connection.requireConnected().assertFailure().code)
        assertEquals("adb_disconnected", connection.rpc("owner", "ping").assertFailure().code)
        verify(exactly = 0) { leases.begin(any()) }
    }

    @Test
    fun staleCleanupCannotRetireAnotherGeneration() = runTest {
        val connection = AdbConnection(mockk(), mockk(relaxed = true), StandardTestDispatcher(testScheduler))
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
        val connection = AdbConnection(mockk(), mockk(relaxed = true), StandardTestDispatcher(testScheduler))

        connection.connect(0).assertFailure()
        assertEquals(AdbConnectionState(), connection.state.value)
    }
}
