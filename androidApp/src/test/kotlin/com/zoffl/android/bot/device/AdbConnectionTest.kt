package com.zoffl.android.bot.device

import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.device.AdbAuthorization
import com.zoffl.android.bot.gateway.device.AdbTransport
import com.zoffl.android.bot.gateway.device.AdbTransportStatus
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.device.AdbConnection
import com.zoffl.android.bot.stateful.device.AdbConnectionState
import com.zoffl.android.bot.stateful.device.generation
import com.zoffl.android.bot.util.Result
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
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
        runCurrent()
        val initial = connection.state.value

        connection.disconnectTransport(expectedGeneration = initial.generation)
        runCurrent()
        val retired = connection.state.value
        assertEquals(AdbConnectionState.Disconnected(generation = initial.generation + 1), retired)

        connection.disconnectTransport(expectedGeneration = initial.generation)
        runCurrent()
        assertEquals(retired, connection.state.value)

        connection.disconnectTransport(expectedGeneration = retired.generation)
        runCurrent()
        assertEquals(AdbConnectionState.Disconnected(generation = retired.generation + 1), connection.state.value)
    }

    @Test
    fun invalidConnectionDoesNotPublishConnectingOrConnectedState() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val connection = AdbConnection(AdbTransport(mockk(), mockk(), mockDispatchers(dispatcher)), mockDispatchers(dispatcher))

        connection.connect(0).assertFailure()
        runCurrent()
        assertEquals(AdbConnectionState.Disconnected(), connection.state.value)
    }

    @Test
    fun statusEventsUpdateConnectionStateInOrder() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val statusEvents = MutableSharedFlow<AdbTransportStatus>(extraBufferCapacity = 8)
        val transport = mockk<AdbTransport> {
            every { this@mockk.statusEvents } returns statusEvents
        }
        val connection = AdbConnection(transport, mockDispatchers(dispatcher))

        statusEvents.tryEmit(AdbTransportStatus.Connecting(authorization = AdbAuthorization.PairingRequired))
        runCurrent()
        assertEquals(AdbConnectionState.Connecting(1L, AdbAuthorization.PairingRequired), connection.state.value)

        statusEvents.tryEmit(AdbTransportStatus.Connected(AdbAuthorization.Accepted))
        runCurrent()
        assertEquals(AdbConnectionState.Connected(2L, AdbAuthorization.Accepted), connection.state.value)

        statusEvents.tryEmit(AdbTransportStatus.Disconnected(AdbAuthorization.Unknown))
        runCurrent()
        assertEquals(AdbConnectionState.Disconnected(3L, AdbAuthorization.Unknown), connection.state.value)
    }

    @Test
    fun disconnectTransportReflectsStatusEventWhenCancelled() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val statusEvents = MutableSharedFlow<AdbTransportStatus>(extraBufferCapacity = 4)
        val entered = CompletableDeferred<Unit>()
        val transport = mockk<AdbTransport> {
            every { this@mockk.statusEvents } returns statusEvents
            coEvery { disconnect(any()) } coAnswers {
                statusEvents.tryEmit(AdbTransportStatus.Disconnected())
                entered.complete(Unit)
                awaitCancellation()
            }
        }
        val connection = AdbConnection(transport, mockDispatchers(dispatcher))
        statusEvents.tryEmit(AdbTransportStatus.Connected())
        runCurrent()
        assertEquals(AdbConnectionState.Connected(generation = 1L), connection.state.value)

        val job = launch { connection.disconnectTransport() }
        entered.await()
        job.cancelAndJoin()
        runCurrent()
        assertEquals(AdbConnectionState.Disconnected(generation = 2L), connection.state.value)
    }

    @Test
    fun connectAndDisconnectUpdateStateDirectlyBeforeReturning() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val transport = mockk<AdbTransport> {
            every { statusEvents } returns emptyFlow()
            coEvery { connect(1234, false) } returns Result.Success(Unit)
            coEvery { disconnect(any()) } returns Result.Success(Unit)
        }
        val connection = AdbConnection(transport, mockDispatchers(dispatcher))

        connection.connect(1234).assertSuccess()
        assertEquals(AdbConnectionState.Connected(generation = 1L), connection.state.value)

        connection.disconnectTransport()
        assertEquals(AdbConnectionState.Disconnected(generation = 2L), connection.state.value)
    }
}
