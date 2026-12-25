package com.zoffl.android.bot.device

import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.device.AdbTransport
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.stateful.device.AdbConnection
import com.zoffl.android.bot.stateful.device.AdbConnectionState
import io.mockk.mockk
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import com.zoffl.android.bot.stateful.device.generation

class AdbConnectionTest {
    @Test
    fun commandsFailWhenNoHelperIsConnected() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val transport = AdbTransport(mockk(), mockk(), mockDispatchers(dispatcher))
        val connection = AdbConnection(transport, mockDispatchers(dispatcher))

        assertEquals(AdbConnectionState.Disconnected(), connection.state.value)
        assertEquals("adb_disconnected", transport.requireConnected().assertFailure().code)
        assertEquals("adb_disconnected", transport.clearTarget("owner").assertFailure().code)
    }

    @Test
    fun staleCleanupCannotRetireAnotherGeneration() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val connection = AdbConnection(AdbTransport(mockk(), mockk(), mockDispatchers(dispatcher)), mockDispatchers(dispatcher))
        val initial = connection.state.value

        connection.disconnectTransport(expectedGeneration = initial.generation)
        val retired = connection.state.value
        assertEquals(AdbConnectionState.Disconnected(generation = initial.generation + 1), retired)

        connection.disconnectTransport(expectedGeneration = initial.generation)
        assertEquals(retired, connection.state.value)

        connection.disconnectTransport(expectedGeneration = retired.generation)
        assertEquals(AdbConnectionState.Disconnected(generation = retired.generation + 1), connection.state.value)
    }

    @Test
    fun invalidConnectionDoesNotPublishConnectingOrConnectedState() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val connection = AdbConnection(AdbTransport(mockk(), mockk(), mockDispatchers(dispatcher)), mockDispatchers(dispatcher))

        connection.connect(0).assertFailure()
        assertEquals(AdbConnectionState.Disconnected(), connection.state.value)
    }
}
