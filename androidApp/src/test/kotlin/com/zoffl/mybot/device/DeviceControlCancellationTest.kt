package com.zoffl.mybot.device

import com.zoffl.mybot.gateway.device.ActionDisplay
import com.zoffl.mybot.gateway.device.DeviceAction
import com.zoffl.mybot.gateway.device.DeviceAdbBackend
import com.zoffl.mybot.gateway.device.DeviceRequest
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.gateway.device.HiddenApps
import com.zoffl.mybot.gateway.settings.ScreenStatus
import com.zoffl.mybot.service.device.DeviceCommandRouter
import com.zoffl.mybot.stateful.device.AdbConnection
import com.zoffl.mybot.stateful.device.AdbConnectionState
import com.zoffl.mybot.stateful.device.AndroidAdbSetup
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.stateful.settings.ScreenCredentials
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.result.assertFailure
import com.zoffl.mybot.result.assertSuccess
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
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DeviceControlCancellationTest {
    @Test
    fun finishingControlRejectsALateBackendResultWithoutReleasingTheNextConversation() = runTest {
        val fixture = Fixture(StandardTestDispatcher(testScheduler))
        val entered = CompletableDeferred<Unit>()
        val complete = CompletableDeferred<Unit>()
        coEvery { fixture.backend.execute(any(), any(), any(), DeviceAction.Type, any()) } coAnswers {
            entered.complete(Unit)
            withContext(NonCancellable) {
                complete.await()
                Result.Success(buildJsonObject { put("typed", true) })
            }
        }
        val first = fixture.control.register(DisplayPolicy.PhysicalAllowed)
        val second = fixture.control.register(DisplayPolicy.PhysicalAllowed)
        val command = async { fixture.execute(first, "type", """{"value":"hello"}""") }
        entered.await()

        val release = fixture.control.finish(first)
        runCurrent()
        assertFalse(release.isCompleted)
        assertEquals("busy", fixture.execute(second).assertFailure().code)
        complete.complete(Unit)
        release.join()
        command.join()

        assertTrue(command.isCancelled)
        fixture.execute(second).assertSuccess()
        fixture.control.unregister(first).join()
        fixture.execute(second).assertSuccess()
        fixture.control.unregister(second).join()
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
        val release = fixture.control.finish(first)
        entered.await()

        val closed = fixture.control.unregister(first)
        fixture.control.resume(first)
        assertEquals("invalid_owner", fixture.control.displayPolicy(first).assertFailure().code)
        assertFalse(closed.isCompleted)
        assertEquals("busy", fixture.execute(second).assertFailure().code)
        complete.complete(Unit)
        release.join()
        closed.join()

        assertEquals("invalid_owner", fixture.execute(first).assertFailure().code)
        fixture.execute(second).assertSuccess()
        fixture.control.unregister(second).join()
    }

    @Test
    fun aTimedOutBatchWaitsForCancellationCleanupAndSkipsLaterActions() = runTest {
        val fixture = Fixture(StandardTestDispatcher(testScheduler))
        val entered = CompletableDeferred<Unit>()
        val cleanupEntered = CompletableDeferred<Unit>()
        val cleanup = CompletableDeferred<Unit>()
        coEvery { fixture.backend.execute(any(), any(), any(), DeviceAction.Type, any()) } coAnswers {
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
        command.join()

        assertTrue(command.isCancelled)
        coVerify(exactly = 0) { fixture.backend.execute(owner, any(), any(), DeviceAction.Screenshot, any()) }
        fixture.execute(owner).assertSuccess()
        fixture.control.unregister(owner).join()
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
        fixture.control.finish(other).join()
        fixture.control.resume(stopped)
        fixture.execute(stopped).assertSuccess()
        fixture.control.unregister(stopped).join()
    }

    private class Fixture(dispatcher: CoroutineDispatcher) {
        private val connectionState = MutableStateFlow(AdbConnectionState(connected = true))
        private val connection = mockk<AdbConnection> {
            every { state } returns connectionState.asStateFlow()
        }
        val hiddenApps = mockk<HiddenApps> {
            every { resolveDisplay(any(), any()) } returns Result.Success(ActionDisplay.Physical)
            coEvery { release(any()) } returns Unit
        }
        val backend = mockk<DeviceAdbBackend> {
            every { forget(any()) } returns Unit
            coEvery { execute(any(), any(), any(), any(), any()) } returns Result.Success(buildJsonObject {})
        }
        private val credentials = mockk<ScreenCredentials> {
            coEvery { requireReady() } returns Result.Success(Unit)
        }
        private val screen = mockk<ScreenStatus> {
            every { unlocked() } returns true
        }
        val control = AndroidDeviceControl(connection, AndroidAdbSetup(connection, mockk(relaxed = true), mockk(relaxed = true), dispatcher), hiddenApps, backend, credentials, screen, dispatcher)
        private val router = DeviceCommandRouter(mockk(), mockk(), mockk(), mockk(), mockk(), mockk(), mockk(), control, hiddenApps)

        suspend fun execute(owner: String, command: String = "screenshot", args: String = "{}") =
            router.execute(DeviceRequest("request", owner, command, Json.parseToJsonElement(args).jsonObject, timeoutMs = 1_000))
    }
}
