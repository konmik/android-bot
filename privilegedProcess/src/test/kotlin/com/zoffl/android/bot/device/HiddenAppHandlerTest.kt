package com.zoffl.android.bot.device

import android.util.Log
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.gateway.device.HiddenAppProcessLock
import com.zoffl.android.bot.gateway.device.HiddenAppSocketTransport
import com.zoffl.android.bot.gateway.device.HiddenCommandAction
import com.zoffl.android.bot.gateway.device.HiddenProtocolEvent
import com.zoffl.android.bot.gateway.device.HiddenProtocolReply
import com.zoffl.android.bot.gateway.device.HiddenProtocolRequest
import com.zoffl.android.bot.gateway.device.HiddenTakeoverEvent
import com.zoffl.android.bot.gateway.device.HiddenTasks
import com.zoffl.android.bot.handler.device.HiddenAppCommandHandler
import com.zoffl.android.bot.handler.device.HiddenAppHandler
import com.zoffl.android.bot.handler.device.HiddenAppRecoveryHandler
import com.zoffl.android.bot.handler.device.HiddenAppUnlockHandler
import com.zoffl.android.bot.handler.device.HiddenTextInputHandler
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.device.HiddenAppOwners
import com.zoffl.android.bot.stateful.device.HiddenDisplaySession
import com.zoffl.android.bot.stateful.device.HiddenDisplaySessionState
import com.zoffl.android.bot.stateful.device.HiddenPreviewSession
import com.zoffl.android.bot.stateful.device.HiddenPreviewStatus
import com.zoffl.android.bot.util.Result
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class HiddenAppHandlerTest {
    @Before
    fun mockAndroidLog() {
        mockkStatic(Log::class)
        every { Log.i(any(), any()) } returns 0
    }

    @After
    fun unmockAndroidLog() {
        unmockkStatic(Log::class)
    }

    private val owners = HiddenAppOwners()
    private val processLock = mockk<HiddenAppProcessLock>(relaxed = true)
    private val transport = mockk<HiddenAppSocketTransport>(relaxed = true)
    private val tasks = mockk<HiddenTasks>(relaxed = true)
    private val displayState = MutableStateFlow(HiddenDisplaySessionState())
    private val previewState = MutableStateFlow<HiddenPreviewStatus>(HiddenPreviewStatus.Disabled)
    private val takeovers = MutableSharedFlow<HiddenTakeoverEvent>(extraBufferCapacity = 4)
    private val displays = mockk<HiddenDisplaySession>(relaxed = true) {
        every { state } returns displayState
        every { this@mockk.takeovers } returns this@HiddenAppHandlerTest.takeovers
    }
    private val preview = mockk<HiddenPreviewSession>(relaxed = true) {
        every { state } returns previewState
    }
    private val textInput = mockk<HiddenTextInputHandler>(relaxed = true)
    private val commandHandler = mockk<HiddenAppCommandHandler>(relaxed = true)
    private val unlockHandler = mockk<HiddenAppUnlockHandler>(relaxed = true)

    private fun createHandler(): HiddenAppHandler = HiddenAppHandler(
        dispatchers = mockDispatchers(Dispatchers.IO),
        owners = owners,
        processLock = processLock,
        transport = transport,
        tasks = tasks,
        displays = displays,
        preview = preview,
        textInput = textInput,
        commandHandler = commandHandler,
        unlockHandler = unlockHandler,
    )

    private fun createRecoveryHandler(): HiddenAppRecoveryHandler = HiddenAppRecoveryHandler(
        processLock = processLock,
        transport = transport,
        tasks = tasks,
        textInput = textInput,
    )

    private fun stubReadyStartup(callbackMode: Boolean = false) {
        coEvery { processLock.acquire(callbackMode, any()) } returns Result.Success(Unit)
        coEvery { tasks.initialize() } returns Result.Success(Unit)
        coEvery { tasks.listRunningTasks() } returns Result.Success(emptyList())
        coEvery { textInput.recoverInputMethod("com.pkg") } returns Result.Success(Unit)
        coEvery { preview.setEnabled(false, "com.pkg") } returns Result.Success(Unit)
    }

    @Test
    fun startupFailureReportsFailureEventAndReleasesResources() = runBlocking {
        coEvery { processLock.acquire(false, any()) } returns Result.Failure(DeviceError("adb_failed", "locked"))
        val handler = createHandler()
        val error = handler.startStdio("com.pkg").assertFailure()
        assertEquals("adb_failed", error.code)
        coVerifyOrder {
            transport.sendEvent(match { it is HiddenProtocolEvent.Failed })
            transport.closeActiveConnection()
            processLock.release()
        }
    }

    @Test
    fun callbackConnectionFailureExitsSilentlyWithoutSendingEvents() = runBlocking {
        coEvery { transport.connectCallback(1234, any()) } returns Result.Failure(DeviceError("adb_failed", "auth failed"))
        val handler = createHandler()
        handler.startCallback("com.pkg", 1234, "a".repeat(64)).assertFailure()
        coVerify(exactly = 0) { transport.sendEvent(any()) }
    }

    @Test
    fun startCleansUpResourcesWhenCancelledDuringInitialization() = runBlocking {
        coEvery { processLock.acquire(false, any()) } returns Result.Success(Unit)
        val started = Channel<Unit>(1)
        coEvery { tasks.initialize() } coAnswers {
            started.trySend(Unit)
            delay(60_000)
            Result.Success(Unit)
        }
        val handler = createHandler()
        var cancelled = false
        val job = launch {
            try {
                handler.startStdio("com.pkg")
            } catch (_: CancellationException) {
                cancelled = true
            }
        }
        started.receive()
        job.cancel()
        job.join()

        assertTrue(cancelled)
        coVerify(exactly = 0) { transport.sendEvent(match { it is HiddenProtocolEvent.Failed }) }
        coVerify { transport.closeActiveConnection() }
        coVerify { transport.closeReconnectListener() }
        coVerify { processLock.release() }
    }

    @Test
    fun recoveryHandlerRunsInputRecoveryClosesTransportAndReleasesLock() = runBlocking {
        coEvery { processLock.acquire(false, any()) } returns Result.Success(Unit)
        coEvery { tasks.initialize() } returns Result.Success(Unit)
        coEvery { textInput.recoverInputMethod("com.pkg") } returns Result.Success(Unit)
        val recovery = createRecoveryHandler()

        recovery.recover("com.pkg").assertSuccess()
        coVerify { textInput.recoverInputMethod("com.pkg") }
        coVerify { processLock.release() }
        coVerify { transport.closeActiveConnection() }
        coVerify(exactly = 0) { transport.sendReady() }
    }

    @Test
    fun recoveryHandlerReportsFailureEventAndReleasesResources() = runBlocking {
        coEvery { processLock.acquire(false, any()) } returns Result.Success(Unit)
        coEvery { tasks.initialize() } returns Result.Failure(DeviceError("adb_failed", "init failed"))
        val recovery = createRecoveryHandler()

        assertEquals("adb_failed", recovery.recover("com.pkg").assertFailure().code)
        coVerifyOrder {
            transport.sendEvent(match { it is HiddenProtocolEvent.Failed && it.message == "init failed" })
            processLock.release()
            transport.closeActiveConnection()
        }
    }

    @Test
    fun shutdownCleansUpFullyBeforeReplyingWithoutDuplicatingCleanup() = runBlocking {
        stubReadyStartup()
        coEvery { transport.readRequest() } returns Result.Success(HiddenProtocolRequest.Shutdown("shut-1"))
        coEvery { displays.close() } throws IllegalStateException("close boom")

        val handler = createHandler()
        handler.startStdio("com.pkg").assertSuccess()
        assertEquals(0, handler.serveAndShutdown())

        coVerifyOrder {
            transport.closeReconnectListener()
            preview.close()
            textInput.recoverInputMethod("com.pkg")
            displays.close()
            processLock.release()
            transport.sendReply(HiddenProtocolReply.SuccessEmpty("shut-1"))
            transport.closeActiveConnection()
        }
        coVerify(exactly = 0) { preview.setEnabled(false, "com.pkg") }
        coVerify(exactly = 1) { preview.close() }
        coVerify(exactly = 1) { displays.close() }
        coVerify(exactly = 1) { processLock.release() }
    }

    @Test
    fun previewObserverDoesNotEmitInitialInactiveState() = runBlocking {
        stubReadyStartup()
        coEvery { transport.readRequest() } returns Result.Success(null)

        val handler = createHandler()
        handler.startStdio("com.pkg").assertSuccess()
        assertEquals(0, handler.serveAndShutdown())

        coVerify(exactly = 0) { transport.sendEvent(HiddenProtocolEvent.PreviewInactive) }
    }

    @Test
    fun subscribesObserversBeforeReadyAndReconnectsWhenAlwaysOn() = runBlocking {
        stubReadyStartup(callbackMode = true)
        coEvery { transport.connectCallback(1234, any()) } returns Result.Success(Unit)
        coEvery { transport.openReconnectListener() } returns Result.Success(Unit)
        every { transport.hasReconnectListener() } returns true
        val readySubscriptionCounts = mutableListOf<Pair<Int, Int>>()
        coEvery { transport.sendReady() } answers {
            readySubscriptionCounts += takeovers.subscriptionCount.value to previewState.subscriptionCount.value
        }
        displayState.value = HiddenDisplaySessionState(alwaysOn = true)
        coEvery { transport.readRequest() } returnsMany listOf(
            Result.Success(null),
            Result.Success(HiddenProtocolRequest.Shutdown("done")),
        )
        coEvery { transport.acceptReconnection() } returns Result.Success(true)

        val handler = createHandler()
        handler.startCallback("com.pkg", 1234, "a".repeat(64)).assertSuccess()
        assertEquals(0, handler.serveAndShutdown())

        assertEquals(listOf(1 to 1, 1 to 1), readySubscriptionCounts)
        coVerify(exactly = 2) { transport.sendReady() }
        coVerify(exactly = 1) { displays.releaseCurrentOwner() }
        coVerify(exactly = 1) { transport.acceptReconnection() }
    }

    @Test
    fun cancelsInFlightCommandRejectsDuplicatesAndRepliesOnUnexpectedExceptions() = runBlocking {
        stubReadyStartup()
        val started = Channel<Unit>(1)
        val cancelled = Channel<Unit>(1)
        val replies = Channel<HiddenProtocolReply>(8)
        coEvery { transport.sendReply(any()) } answers {
            replies.trySend(firstArg())
        }
        coEvery { commandHandler.execute(match { it.id == "cmd-1" }, "com.pkg") } coAnswers {
            started.trySend(Unit)
            try {
                delay(60_000)
                HiddenProtocolReply.SuccessEmpty("cmd-1")
            } finally {
                cancelled.trySend(Unit)
            }
        }
        coEvery { commandHandler.execute(match { it.id == "cmd-boom" }, "com.pkg") } throws IllegalStateException("cmd boom")
        coEvery { preview.setEnabled(true, "com.pkg") } throws IllegalStateException("preview boom")

        var step = 0
        coEvery { transport.readRequest() } coAnswers {
            when (step++) {
                0 -> Result.Success(HiddenProtocolRequest.Command("cmd-1", "o1", HiddenCommandAction.Ping))
                1 -> {
                    started.receive()
                    Result.Success(HiddenProtocolRequest.Command("cmd-1", "o1", HiddenCommandAction.Ping))
                }
                2 -> Result.Success(HiddenProtocolRequest.Cancel("cmd-1"))
                3 -> {
                    cancelled.receive()
                    Result.Success(HiddenProtocolRequest.Preview("p1", true))
                }
                4 -> Result.Success(HiddenProtocolRequest.VirtualScreenPolicy("v1", true))
                5 -> Result.Success(HiddenProtocolRequest.Command("cmd-boom", "o1", HiddenCommandAction.Ping))
                else -> {
                    repeat(4) { replies.receive() }
                    Result.Success(HiddenProtocolRequest.Shutdown("shut-1"))
                }
            }
        }

        val handler = createHandler()
        handler.startStdio("com.pkg").assertSuccess()
        assertEquals(0, handler.serveAndShutdown())

        coVerify { transport.sendReply(match { it is HiddenProtocolReply.Failure && it.id == "cmd-1" && it.error.code == "invalid_arguments" }) }
        coVerify(exactly = 0) { transport.sendReply(HiddenProtocolReply.SuccessEmpty("cmd-1")) }
        coVerify { transport.sendReply(match { it is HiddenProtocolReply.Failure && it.id == "p1" && it.error.message == "preview boom" }) }
        coVerify { transport.sendReply(HiddenProtocolReply.SuccessEmpty("v1")) }
        coVerify { transport.sendReply(match { it is HiddenProtocolReply.Failure && it.id == "cmd-boom" && it.error.message == "cmd boom" }) }
    }

    @Test
    fun preservesNonZeroExitCodeAcrossReconnect() = runBlocking {
        stubReadyStartup(callbackMode = true)
        coEvery { transport.connectCallback(1234, any()) } returns Result.Success(Unit)
        coEvery { transport.openReconnectListener() } returns Result.Success(Unit)
        every { transport.hasReconnectListener() } returns true
        displayState.value = HiddenDisplaySessionState(alwaysOn = true)
        coEvery { transport.readRequest() } returnsMany listOf(
            Result.Failure(DeviceError("adb_failed", "socket broken")),
            Result.Success(HiddenProtocolRequest.Shutdown("done")),
        )
        coEvery { transport.acceptReconnection() } returns Result.Success(true)

        val handler = createHandler()
        handler.startCallback("com.pkg", 1234, "a".repeat(64)).assertSuccess()
        assertEquals(1, handler.serveAndShutdown())
    }
}
