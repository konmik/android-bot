package com.zoffl.android.bot.device

import com.zoffl.android.bot.fixtures.mockAnalyticsTracker
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.device.ActionDisplay
import com.zoffl.android.bot.gateway.device.DeviceAdbBackend
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.gateway.device.HiddenApps
import com.zoffl.android.bot.gateway.device.ScreenshotResult
import com.zoffl.android.bot.gateway.device.decodeDeviceRequest
import com.zoffl.android.bot.gateway.settings.ScreenStatus
import com.zoffl.android.bot.service.device.DeviceCommandRouter
import com.zoffl.android.bot.stateful.device.AdbConnection
import com.zoffl.android.bot.stateful.device.AdbConnectionState
import com.zoffl.android.bot.stateful.device.AdbInputLease
import com.zoffl.android.bot.stateful.device.AdbInputSession
import com.zoffl.android.bot.stateful.device.AdbSetupState
import com.zoffl.android.bot.stateful.device.AndroidAdbSetup
import com.zoffl.android.bot.stateful.device.AndroidDeviceControl
import com.zoffl.android.bot.stateful.device.DeviceControlLeases
import com.zoffl.android.bot.stateful.settings.ScreenCredentials
import com.zoffl.android.bot.util.Result
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DeviceControlCancellationTest {
    @Test
    fun finishingControlRejectsALateBackendResultWithoutReleasingTheNextConversation() = runTest {
        val fixture = Fixture(StandardTestDispatcher(testScheduler))
        val entered = CompletableDeferred<Unit>()
        val complete = CompletableDeferred<Unit>()
        coEvery { fixture.backend.type(any(), any(), any(), any()) } coAnswers {
            entered.complete(Unit)
            withContext(NonCancellable) {
                complete.await()
                Result.Success(Unit)
            }
        }
        val first = fixture.control.register(DisplayPolicy.PhysicalAllowed)
        val second = fixture.control.register(DisplayPolicy.PhysicalAllowed)
        val command = async { fixture.execute(first, "type", """{"value":"hello"}""") }
        entered.await()

        val release = launch { fixture.control.finish(first) }
        runCurrent()
        assertFalse(release.isCompleted)
        assertEquals("busy", fixture.execute(second).assertFailure().code)
        complete.complete(Unit)
        release.join()

        assertEquals("cancelled", command.await().assertFailure().code)
        fixture.execute(second).assertSuccess()
        fixture.control.unregister(first)
        fixture.execute(second).assertSuccess()
        fixture.control.unregister(second)
    }

    @Test
    fun unregisterDuringReleaseRevokesTheOwnerBeforeCleanupCompletes() = runTest {
        val fixture = Fixture(StandardTestDispatcher(testScheduler))
        val entered = CompletableDeferred<Unit>()
        val complete = CompletableDeferred<Unit>()
        val first = fixture.control.register(DisplayPolicy.PhysicalAllowed)
        val second = fixture.control.register(DisplayPolicy.PhysicalAllowed)
        coEvery { fixture.hiddenApps.release(first) } coAnswers {
            entered.complete(Unit)
            complete.await()
        }
        fixture.execute(first).assertSuccess()
        val release = launch { fixture.control.finish(first) }
        entered.await()

        val closed = launch { fixture.control.unregister(first) }
        runCurrent()
        fixture.control.resume(first)
        assertEquals("invalid_owner", fixture.control.displayPolicy(first).assertFailure().code)
        assertFalse(closed.isCompleted)
        assertEquals("busy", fixture.execute(second).assertFailure().code)
        complete.complete(Unit)
        release.join()
        closed.join()

        assertEquals("invalid_owner", fixture.execute(first).assertFailure().code)
        fixture.execute(second).assertSuccess()
        fixture.control.unregister(second)
    }

    @Test
    fun aTimedOutBatchWaitsForCancellationCleanupAndSkipsLaterActions() = runTest {
        val fixture = Fixture(StandardTestDispatcher(testScheduler))
        val entered = CompletableDeferred<Unit>()
        val cleanupEntered = CompletableDeferred<Unit>()
        val cleanup = CompletableDeferred<Unit>()
        coEvery { fixture.backend.type(any(), any(), any(), any()) } coAnswers {
            entered.complete(Unit)
            try { awaitCancellation() }
            finally {
                withContext(NonCancellable) {
                    cleanupEntered.complete(Unit)
                    cleanup.await()
                }
            }
        }
        val owner = fixture.control.register(DisplayPolicy.PhysicalAllowed)
        val command = async {
            fixture.execute(owner, "batch", """{"actions":[{"command":"type","args":{"value":"hello"},"timeoutMs":50},{"command":"screenshot","timeoutMs":50}]}""")
        }
        entered.await()

        advanceTimeBy(50)
        runCurrent()
        cleanupEntered.await()
        assertFalse(command.isCompleted)
        assertEquals("busy", fixture.execute(owner).assertFailure().code)
        cleanup.complete(Unit)

        assertEquals("timeout", command.await().assertFailure().code)
        coVerify(exactly = 0) { fixture.backend.screenshot(owner, any()) }
        fixture.execute(owner).assertSuccess()
        fixture.control.unregister(owner)
    }

    @Test
    fun stopBetweenCommandsBlocksTheConversationUntilResume() = runTest {
        val fixture = Fixture(StandardTestDispatcher(testScheduler))
        val stopped = fixture.control.register(DisplayPolicy.PhysicalAllowed)
        val other = fixture.control.register(DisplayPolicy.PhysicalAllowed)
        fixture.execute(stopped).assertSuccess()

        fixture.control.stop()
        runCurrent()

        assertEquals("cancelled", fixture.execute(stopped).assertFailure().code)
        fixture.execute(other).assertSuccess()
        fixture.control.finish(other)
        fixture.control.resume(stopped)
        fixture.execute(stopped).assertSuccess()
        fixture.control.unregister(stopped)
    }

    private class Fixture(dispatcher: CoroutineDispatcher) {
        private val connectionState = MutableStateFlow<AdbConnectionState>(AdbConnectionState.Connected(generation = 0))
        private val connection = mockk<AdbConnection> {
            every { state } returns connectionState.asStateFlow()
        }
        private val setup = mockk<AndroidAdbSetup> {
            every { state } returns MutableStateFlow(AdbSetupState()).asStateFlow()
        }
        val hiddenApps = mockk<HiddenApps> {
            every { resolveDisplay(any(), any()) } returns Result.Success(ActionDisplay.Physical)
            coEvery { release(any()) } returns Unit
        }
        val backend = mockk<DeviceAdbBackend> {
            every { forget(any()) } returns Unit
            coEvery { screenshot(any(), any()) } returns Result.Success(ScreenshotResult("shot", 0, 0, "/p.png", 10, 10, 10, 10, 1.0, 1.0))
            coEvery { type(any(), any(), any(), any()) } returns Result.Success(Unit)
        }
        private val credentials = mockk<ScreenCredentials> {
            coEvery { requireUnlocked(any()) } returns Result.Success(Unit)
        }
        private val inputSession = mockk<AdbInputSession>(relaxUnitFun = true) {
            every { beginLease(any()) } returns AdbInputLease("lease", Long.MAX_VALUE)
        }
        val control = AndroidDeviceControl(connection, setup, hiddenApps, backend, inputSession, credentials, DeviceControlLeases(mockDispatchers(dispatcher)), mockDispatchers(dispatcher))
        private val router = DeviceCommandRouter(mockk(), mockk(), mockk(), mockk(), mockk(), mockk(), control, hiddenApps, mockAnalyticsTracker())

        suspend fun execute(owner: String, command: String = "screenshot", args: String = "{}") =
            when (val decoded = decodeDeviceRequest("""{"id":"request","owner":"$owner","command":"$command","args":$args,"timeoutMs":1000}""")) {
                is Result.Failure -> Result.Failure(decoded.error.error)
                is Result.Success -> router.execute(decoded.value)
            }
    }
}
