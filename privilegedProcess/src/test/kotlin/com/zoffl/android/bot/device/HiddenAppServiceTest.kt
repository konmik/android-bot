package com.zoffl.android.bot.device

import android.util.Log
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.gateway.device.HiddenAppProcessLock
import com.zoffl.android.bot.gateway.device.HiddenAppSocketTransport
import com.zoffl.android.bot.gateway.device.HiddenProtocolEvent
import com.zoffl.android.bot.gateway.device.HiddenProtocolReply
import com.zoffl.android.bot.gateway.device.HiddenProtocolRequest
import com.zoffl.android.bot.gateway.device.HiddenTakeoverEvent
import com.zoffl.android.bot.gateway.device.HiddenTasks
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.service.device.HiddenAppCommandExecutor
import com.zoffl.android.bot.service.device.HiddenAppService
import com.zoffl.android.bot.service.device.HiddenAppUnlockHandler
import com.zoffl.android.bot.service.device.HiddenServiceStartOutcome
import com.zoffl.android.bot.service.device.HiddenTextInputController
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

class HiddenAppServiceTest {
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
        every { this@mockk.takeovers } returns this@HiddenAppServiceTest.takeovers
    }
    private val preview = mockk<HiddenPreviewSession>(relaxed = true) {
        every { state } returns previewState
    }
    private val textInput = mockk<HiddenTextInputController>(relaxed = true)
    private val commandExecutor = mockk<HiddenAppCommandExecutor>(relaxed = true)
    private val unlockHandler = mockk<HiddenAppUnlockHandler>(relaxed = true)

    private fun createService(): HiddenAppService = HiddenAppService(
        dispatchers = mockDispatchers(Dispatchers.IO),
        owners = owners,
        processLock = processLock,
        transport = transport,
        tasks = tasks,
        displays = displays,
        preview = preview,
        textInput = textInput,
        commandExecutor = commandExecutor,
        unlockHandler = unlockHandler,
    )

    @Test
    fun missingPackageReportsStartupFailureAndReleasesResources() = runBlocking {
        val service = createService()
        val error = service.start(emptyArray()).assertFailure()
        assertEquals("invalid_arguments", error.code)
        coVerifyOrder {
            transport.sendEvent(match { it is HiddenProtocolEvent.Failed })
            transport.closeActiveConnection()
            processLock.release()
        }
    }

    @Test
    fun callbackConnectionFailureExitsSilentlyWithoutSendingEvents() = runBlocking {
        coEvery { transport.connectCallback(1234, any()) } returns Result.Failure(DeviceError("adb_failed", "auth failed"))
        val service = createService()
        service.start(arrayOf("com.pkg", "--callback", "1234", "a".repeat(64))).assertFailure()
        coVerify(exactly = 0) { transport.sendEvent(any()) }
    }

    @Test
    fun recoverModeRunsInputRecoveryAndReleasesLock() = runBlocking {
        coEvery { processLock.acquire(false, any()) } returns Result.Success(Unit)
        coEvery { tasks.initialize() } returns Result.Success(Unit)
        coEvery { textInput.recoverInput("com.pkg") } returns Result.Success(Unit)
        val service = createService()

        assertEquals(HiddenServiceStartOutcome.RecoveryCompleted, service.start(arrayOf("com.pkg", "--recover")).assertSuccess())
        coVerify { textInput.recoverInput("com.pkg") }
        coVerify { processLock.release() }
        coVerify(exactly = 0) { transport.sendReady() }
    }

    @Test
    fun shutdownCleansUpBeforeReplyingAndIsolatesCleanupErrors() = runBlocking {
        coEvery { processLock.acquire(false, any()) } returns Result.Success(Unit)
        coEvery { tasks.initialize() } returns Result.Success(Unit)
        coEvery { tasks.listRunningTasks() } returns Result.Success(emptyList())
        coEvery { textInput.recoverInput("com.pkg") } returns Result.Success(Unit)
        coEvery { preview.setEnabled(false, "com.pkg") } returns Result.Success(Unit)
        coEvery { transport.readRequest() } returns Result.Success(HiddenProtocolRequest.Shutdown("shut-1"))
        coEvery { displays.close() } throws IllegalStateException("close boom")

        val service = createService()
        assertEquals(HiddenServiceStartOutcome.ReadyToServe, service.start(arrayOf("com.pkg")).assertSuccess())
        assertEquals(0, service.serveAndShutdown())

        coVerifyOrder {
            transport.closeReconnectListener()
            preview.setEnabled(false, "com.pkg")
            textInput.recoverInput("com.pkg")
            displays.destroyVirtualDisplay()
            transport.sendReply(HiddenProtocolReply.SuccessEmpty("shut-1"))
            transport.closeActiveConnection()
            preview.close()
            displays.close()
            processLock.release()
        }
    }

    @Test
    fun previewObserverDoesNotEmitInitialInactiveState() = runBlocking {
        coEvery { processLock.acquire(false, any()) } returns Result.Success(Unit)
        coEvery { tasks.initialize() } returns Result.Success(Unit)
        coEvery { tasks.listRunningTasks() } returns Result.Success(emptyList())
        coEvery { textInput.recoverInput("com.pkg") } returns Result.Success(Unit)
        coEvery { preview.setEnabled(false, "com.pkg") } returns Result.Success(Unit)
        coEvery { transport.readRequest() } returns Result.Success(null)

        val service = createService()
        assertEquals(HiddenServiceStartOutcome.ReadyToServe, service.start(arrayOf("com.pkg")).assertSuccess())
        assertEquals(0, service.serveAndShutdown())

        coVerify(exactly = 0) { transport.sendEvent(HiddenProtocolEvent.PreviewInactive) }
    }

    @Test
    fun reconnectsWhenAlwaysOnAndListenerOpen() = runBlocking {
        coEvery { processLock.acquire(true, any()) } returns Result.Success(Unit)
        coEvery { transport.connectCallback(1234, any()) } returns Result.Success(Unit)
        coEvery { transport.openReconnectListener() } returns Result.Success(Unit)
        every { transport.hasReconnectListener() } returns true
        coEvery { tasks.initialize() } returns Result.Success(Unit)
        coEvery { tasks.listRunningTasks() } returns Result.Success(emptyList())
        coEvery { textInput.recoverInput("com.pkg") } returns Result.Success(Unit)
        coEvery { preview.setEnabled(false, "com.pkg") } returns Result.Success(Unit)
        displayState.value = HiddenDisplaySessionState(alwaysOn = true)
        coEvery { transport.readRequest() } returnsMany listOf(
            Result.Success(null),
            Result.Success(HiddenProtocolRequest.Shutdown("done")),
        )
        coEvery { transport.acceptReconnection() } returns Result.Success(true)

        val service = createService()
        assertEquals(HiddenServiceStartOutcome.ReadyToServe, service.start(arrayOf("com.pkg", "--callback", "1234", "a".repeat(64))).assertSuccess())
        assertEquals(0, service.serveAndShutdown())

        coVerify(exactly = 2) { transport.sendReady() }
        coVerify(exactly = 1) { displays.releaseCurrentOwner() }
        coVerify(exactly = 1) { transport.acceptReconnection() }
    }
}
