package com.zoffl.mybot.device

import com.zoffl.mybot.fixtures.mockAdbConnection
import com.zoffl.mybot.fixtures.mockDispatchers
import com.zoffl.mybot.gateway.device.AdbPreviewEvent
import com.zoffl.mybot.gateway.device.AdbTransport
import com.zoffl.mybot.gateway.device.DeviceError
import com.zoffl.mybot.gateway.device.VIRTUAL_SCREEN_PREVIEW_AREA_FRACTION
import com.zoffl.mybot.gateway.device.VIRTUAL_SCREEN_PREVIEW_LINEAR_SCALE
import com.zoffl.mybot.gateway.device.virtualScreenPreviewSize
import com.zoffl.mybot.stateful.device.AdbConnectionState
import com.zoffl.mybot.stateful.device.VirtualScreenPreview
import com.zoffl.mybot.stateful.device.VirtualScreenPreviewState
import com.zoffl.mybot.stateful.device.reconcileVirtualScreenPreview
import com.zoffl.mybot.ui.chat.computeVirtualScreenPreviewDp
import com.zoffl.mybot.util.Result
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlin.math.abs
import kotlin.math.roundToInt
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
    @Test
    fun hiddenToggleAndHideSyncWithTransportIdempotently() = runTest {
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
        val preview = VirtualScreenPreview(transport, mockAdbConnection(connectionState), mockDispatchers(dispatcher))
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
        assertEquals(listOf(true), calls)

        preview.toggle()
        runCurrent()
        assertEquals(VirtualScreenPreviewState.Hidden, preview.state.value)
        assertEquals(listOf(true, false), calls)

        preview.hide()
        runCurrent()
        assertEquals(listOf(true, false), calls)
    }

    @Test
    fun frameAndInactiveEventsUpdateStateAndFilterStaleGenerations() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val connectionState = MutableStateFlow<AdbConnectionState>(AdbConnectionState.Connected(generation = 2L))
        val previewEvents = MutableSharedFlow<AdbPreviewEvent>(extraBufferCapacity = 8)
        val transport = mockk<AdbTransport> {
            every { this@mockk.previewEvents } returns previewEvents
            coEvery { setPreviewEnabled(any()) } returns Result.Success(Unit)
        }
        val preview = VirtualScreenPreview(transport, mockAdbConnection(connectionState), mockDispatchers(dispatcher))
        runCurrent()

        previewEvents.tryEmit(AdbPreviewEvent.Frame(2L, 254, 571, "hidden-ignored"))
        runCurrent()
        assertEquals(VirtualScreenPreviewState.Hidden, preview.state.value)

        preview.toggle()
        runCurrent()
        assertEquals(VirtualScreenPreviewState.Inactive, preview.state.value)

        previewEvents.tryEmit(AdbPreviewEvent.Frame(1L, 254, 571, "stale-generation"))
        runCurrent()
        assertEquals(VirtualScreenPreviewState.Inactive, preview.state.value)

        previewEvents.tryEmit(AdbPreviewEvent.Frame(2L, 254, 571, "frame-one"))
        runCurrent()
        val first = assertIs<VirtualScreenPreviewState.Frame>(preview.state.value)
        assertEquals(254, first.width)
        assertEquals(571, first.height)
        assertEquals("frame-one", first.jpegBase64)
        assertEquals(2L, first.connectionGeneration)

        previewEvents.tryEmit(AdbPreviewEvent.Frame(2L, 254, 571, "frame-two"))
        runCurrent()
        val second = assertIs<VirtualScreenPreviewState.Frame>(preview.state.value)
        assertEquals("frame-two", second.jpegBase64)
        assertTrue(second.revision > first.revision)

        previewEvents.tryEmit(AdbPreviewEvent.Inactive(1L))
        runCurrent()
        assertEquals(second, preview.state.value)

        previewEvents.tryEmit(AdbPreviewEvent.Inactive(2L))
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
        val preview = VirtualScreenPreview(transport, mockAdbConnection(connectionState), mockDispatchers(dispatcher))
        runCurrent()

        preview.toggle()
        runCurrent()
        assertEquals(VirtualScreenPreviewState.Disconnected, preview.state.value)
        assertTrue(calls.isEmpty())

        connectionState.value = AdbConnectionState.Connected(generation = 1L)
        runCurrent()
        assertEquals(VirtualScreenPreviewState.Inactive, preview.state.value)
        assertEquals(listOf(1L to true), calls)

        previewEvents.tryEmit(AdbPreviewEvent.Frame(1L, 200, 400, "gen-1"))
        runCurrent()
        assertIs<VirtualScreenPreviewState.Frame>(preview.state.value)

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
        val preview = VirtualScreenPreview(transport, mockAdbConnection(connectionState), mockDispatchers(dispatcher))
        runCurrent()

        preview.toggle()
        runCurrent()
        assertEquals(1, attempts)

        connectionState.value = AdbConnectionState.Connected(generation = 2L)
        runCurrent()
        assertEquals(2, attempts)
    }

    @Test
    fun reconcileVirtualScreenPreviewPreservesMatchingGenerationFrame() {
        val frame = VirtualScreenPreviewState.Frame(200, 400, "abc", 1L, 5L)
        assertEquals(VirtualScreenPreviewState.Hidden, reconcileVirtualScreenPreview(VirtualScreenPreviewState.Hidden, AdbConnectionState.Connected(5L)))
        assertEquals(VirtualScreenPreviewState.Disconnected, reconcileVirtualScreenPreview(frame, AdbConnectionState.Disconnected(5L)))
        assertEquals(frame, reconcileVirtualScreenPreview(frame, AdbConnectionState.Connected(5L)))
        assertEquals(VirtualScreenPreviewState.Inactive, reconcileVirtualScreenPreview(frame, AdbConnectionState.Connected(6L)))
    }

    @Test
    fun virtualScreenPreviewSizeScalesByOneEighthAreaAndCoercesPositive() {
        assertEquals(
            (720 * VIRTUAL_SCREEN_PREVIEW_LINEAR_SCALE).roundToInt() to (1616 * VIRTUAL_SCREEN_PREVIEW_LINEAR_SCALE).roundToInt(),
            virtualScreenPreviewSize(720, 1616),
        )
        assertEquals(1 to 1, virtualScreenPreviewSize(0, 0))
        assertEquals(1 to 1, virtualScreenPreviewSize(1, 1))
    }

    @Test
    fun computeVirtualScreenPreviewDpMatchesOneEighthAreaAndClampsProportionally() {
        val (portraitW, portraitH) = computeVirtualScreenPreviewDp(
            screenWidthDp = 400f,
            screenHeightDp = 800f,
            frameWidth = null,
            frameHeight = null,
            maxWidthDp = 380f,
            maxHeightDp = 600f,
        )
        assertEquals(400f * 800f * VIRTUAL_SCREEN_PREVIEW_AREA_FRACTION.toFloat(), portraitW * portraitH, 0.5f)
        assertEquals(0.5f, portraitW / portraitH, 0.001f)

        val (landscapeW, landscapeH) = computeVirtualScreenPreviewDp(
            screenWidthDp = 400f,
            screenHeightDp = 800f,
            frameWidth = 1600,
            frameHeight = 800,
            maxWidthDp = 380f,
            maxHeightDp = 600f,
        )
        assertEquals(400f * 800f * VIRTUAL_SCREEN_PREVIEW_AREA_FRACTION.toFloat(), landscapeW * landscapeH, 0.5f)
        assertEquals(2.0f, landscapeW / landscapeH, 0.001f)

        val (clampedW, clampedH) = computeVirtualScreenPreviewDp(
            screenWidthDp = 400f,
            screenHeightDp = 800f,
            frameWidth = 720,
            frameHeight = 1440,
            maxWidthDp = 100f,
            maxHeightDp = 150f,
        )
        assertTrue(clampedW <= 100.01f && clampedH <= 150.01f)
        assertTrue(abs((clampedW / clampedH) - 0.5f) < 0.001f)
    }
}
