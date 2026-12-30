package com.zoffl.android.bot.device

import android.view.Surface
import com.zoffl.android.bot.fixtures.mockAdbConnection
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.device.AdbPreviewEvent
import com.zoffl.android.bot.gateway.device.AdbTransport
import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.gateway.device.PreviewSurfaceGateway
import com.zoffl.android.bot.stateful.device.AdbConnectionState
import com.zoffl.android.bot.stateful.device.VirtualScreenPreview
import com.zoffl.android.bot.stateful.device.VirtualScreenPreviewState
import com.zoffl.android.bot.stateful.device.generation
import com.zoffl.android.bot.util.Result
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlin.test.assertIs
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VirtualScreenPreviewTest {
    private fun validSurface(): Surface = mockk {
        every { isValid } returns true
    }

    @Test
    fun surfaceAttachDetachToggleAndHideSyncWithTransportIdempotently() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val connectionState = MutableStateFlow<AdbConnectionState>(AdbConnectionState.Connected(generation = 1L))
        val previewEvents = MutableSharedFlow<AdbPreviewEvent>(extraBufferCapacity = 4)
        val calls = mutableListOf<Boolean>()
        val transport = mockk<AdbTransport> {
            every { this@mockk.previewEvents } returns previewEvents
            coEvery { setPreviewEnabled(any()) } coAnswers {
                calls.add(firstArg())
                Result.Success(Unit)
            }
        }
        val connection = mockAdbConnection(connectionState)
        val surfaceGateway = PreviewSurfaceGateway()
        val preview = VirtualScreenPreview(connection, transport, surfaceGateway, mockDispatchers(dispatcher))
        runCurrent()

        assertEquals(VirtualScreenPreviewState.Hidden, preview.state.value)
        assertTrue(calls.isEmpty())

        preview.hide()
        runCurrent()
        assertEquals(VirtualScreenPreviewState.Hidden, preview.state.value)
        assertTrue(calls.isEmpty())

        preview.toggle()
        runCurrent()
        assertEquals(VirtualScreenPreviewState.Inactive, preview.state.value)
        assertTrue(calls.isEmpty())

        val firstSurface = validSurface()
        preview.attachSurface(firstSurface)
        runCurrent()
        assertEquals(listOf(true), calls)

        val secondSurface = validSurface()
        preview.attachSurface(secondSurface)
        runCurrent()
        assertEquals(listOf(true, true), calls)

        preview.detachSurface(firstSurface)
        runCurrent()
        assertEquals(listOf(true, true), calls)

        preview.detachSurface(secondSurface)
        runCurrent()
        assertEquals(listOf(true, true, false), calls)

        preview.attachSurface(secondSurface)
        runCurrent()
        assertEquals(listOf(true, true, false, true), calls)

        preview.toggle()
        runCurrent()
        assertEquals(VirtualScreenPreviewState.Hidden, preview.state.value)
        assertEquals(listOf(true, true, false, true, false), calls)

        preview.hide()
        runCurrent()
        assertEquals(listOf(true, true, false, true, false), calls)
    }

    @Test
    fun activeAndInactiveEventsUpdateStateOnlyWhenVisibleAndConnected() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val connectionState = MutableStateFlow<AdbConnectionState>(AdbConnectionState.Connected(generation = 2L))
        val previewEvents = MutableSharedFlow<AdbPreviewEvent>(extraBufferCapacity = 8)
        val transport = mockk<AdbTransport> {
            every { this@mockk.previewEvents } returns previewEvents
            coEvery { setPreviewEnabled(any()) } returns Result.Success(Unit)
        }
        val connection = mockAdbConnection(connectionState)
        val preview = VirtualScreenPreview(connection, transport, PreviewSurfaceGateway(), mockDispatchers(dispatcher))
        runCurrent()

        previewEvents.tryEmit(AdbPreviewEvent.Active(720, 1616))
        runCurrent()
        assertEquals(VirtualScreenPreviewState.Hidden, preview.state.value)

        preview.toggle()
        runCurrent()
        assertEquals(VirtualScreenPreviewState.Inactive, preview.state.value)

        previewEvents.tryEmit(AdbPreviewEvent.Active(720, 1616))
        runCurrent()
        val first = assertIs<VirtualScreenPreviewState.Active>(preview.state.value)
        assertEquals(720, first.width)
        assertEquals(1616, first.height)
        assertEquals(2L, first.connectionGeneration)

        previewEvents.tryEmit(AdbPreviewEvent.Active(1616, 720))
        runCurrent()
        val rotated = assertIs<VirtualScreenPreviewState.Active>(preview.state.value)
        assertEquals(1616, rotated.width)
        assertEquals(720, rotated.height)

        previewEvents.tryEmit(AdbPreviewEvent.Inactive)
        runCurrent()
        assertEquals(VirtualScreenPreviewState.Inactive, preview.state.value)
    }

    @Test
    fun disconnectAndReconnectReconcileStateAndResyncPreview() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val connectionState = MutableStateFlow<AdbConnectionState>(AdbConnectionState.Disconnected(generation = 0L))
        val previewEvents = MutableSharedFlow<AdbPreviewEvent>(extraBufferCapacity = 8)
        val calls = mutableListOf<Pair<Long, Boolean>>()
        val transport = mockk<AdbTransport> {
            every { this@mockk.previewEvents } returns previewEvents
            coEvery { setPreviewEnabled(any()) } coAnswers {
                calls.add(connectionState.value.generation to firstArg())
                Result.Success(Unit)
            }
        }
        val connection = mockAdbConnection(connectionState)
        val surfaceGateway = PreviewSurfaceGateway()
        val preview = VirtualScreenPreview(connection, transport, surfaceGateway, mockDispatchers(dispatcher))
        runCurrent()

        preview.toggle()
        preview.attachSurface(validSurface())
        runCurrent()
        assertEquals(VirtualScreenPreviewState.Disconnected, preview.state.value)
        assertTrue(calls.isEmpty())

        connectionState.value = AdbConnectionState.Connected(generation = 1L)
        runCurrent()
        assertEquals(VirtualScreenPreviewState.Inactive, preview.state.value)
        assertEquals(listOf(1L to true), calls)

        previewEvents.tryEmit(AdbPreviewEvent.Active(720, 1616))
        runCurrent()
        assertIs<VirtualScreenPreviewState.Active>(preview.state.value)

        connectionState.value = AdbConnectionState.Disconnected(generation = 2L)
        runCurrent()
        assertEquals(VirtualScreenPreviewState.Disconnected, preview.state.value)

        connectionState.value = AdbConnectionState.Connected(generation = 3L)
        runCurrent()
        assertEquals(VirtualScreenPreviewState.Inactive, preview.state.value)
        assertEquals(listOf(1L to true, 3L to true), calls)
    }

    @Test
    fun failedSyncRetriesOnNextSignal() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val connectionState = MutableStateFlow<AdbConnectionState>(AdbConnectionState.Connected(generation = 1L))
        val previewEvents = MutableSharedFlow<AdbPreviewEvent>(extraBufferCapacity = 4)
        var attempts = 0
        val transport = mockk<AdbTransport> {
            every { this@mockk.previewEvents } returns previewEvents
            coEvery { setPreviewEnabled(true) } coAnswers {
                attempts += 1
                if (attempts == 1) Result.Failure(DeviceError("adb_failed", "busy"))
                else Result.Success(Unit)
            }
            coEvery { setPreviewEnabled(false) } returns Result.Success(Unit)
        }
        val connection = mockAdbConnection(connectionState)
        val surfaceGateway = PreviewSurfaceGateway()
        val preview = VirtualScreenPreview(connection, transport, surfaceGateway, mockDispatchers(dispatcher))
        runCurrent()

        preview.attachSurface(validSurface())
        runCurrent()
        assertEquals(0, attempts)

        preview.toggle()
        runCurrent()
        assertEquals(1, attempts)

        connectionState.value = AdbConnectionState.Connected(generation = 2L)
        runCurrent()
        assertEquals(2, attempts)
    }

    @Test
    fun transportExceptionDuringPreviewSyncRetriesOnNextSignal() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val connectionState = MutableStateFlow<AdbConnectionState>(AdbConnectionState.Connected(generation = 1L))
        val previewEvents = MutableSharedFlow<AdbPreviewEvent>(extraBufferCapacity = 4)
        var attempts = 0
        val transport = mockk<AdbTransport> {
            every { this@mockk.previewEvents } returns previewEvents
            coEvery { setPreviewEnabled(true) } coAnswers {
                attempts += 1
                if (attempts == 1) throw IllegalStateException("Transient error")
                Result.Success(Unit)
            }
            coEvery { setPreviewEnabled(false) } returns Result.Success(Unit)
        }
        val connection = mockAdbConnection(connectionState)
        val surfaceGateway = PreviewSurfaceGateway()
        val preview = VirtualScreenPreview(connection, transport, surfaceGateway, mockDispatchers(dispatcher))
        runCurrent()

        preview.attachSurface(validSurface())
        runCurrent()
        preview.toggle()
        runCurrent()
        assertEquals(1, attempts)

        connectionState.value = AdbConnectionState.Disconnected(generation = 2L)
        runCurrent()
        previewEvents.tryEmit(AdbPreviewEvent.Active(720, 1616))
        runCurrent()
        assertEquals(VirtualScreenPreviewState.Disconnected, preview.state.value)

        connectionState.value = AdbConnectionState.Connected(generation = 3L)
        runCurrent()
        assertEquals(2, attempts)
    }
}
