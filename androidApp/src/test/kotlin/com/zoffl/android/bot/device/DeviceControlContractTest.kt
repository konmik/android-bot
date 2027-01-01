package com.zoffl.android.bot.device

import com.zoffl.android.bot.fixtures.mockAppAnalytics

import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.device.ActionDisplay
import com.zoffl.android.bot.gateway.device.AdbAuthorization
import com.zoffl.android.bot.gateway.device.DeviceAdbBackend
import com.zoffl.android.bot.gateway.device.DeviceError
import com.zoffl.android.bot.gateway.device.DeviceResult
import com.zoffl.android.bot.gateway.device.DeviceSocketGateway
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.gateway.device.HiddenApps
import com.zoffl.android.bot.gateway.device.IntentLaunchSpec
import com.zoffl.android.bot.gateway.device.LaunchResult
import com.zoffl.android.bot.gateway.device.ScreenshotResult
import com.zoffl.android.bot.gateway.device.decodeDeviceRequest
import com.zoffl.android.bot.gateway.device.encodeDeviceResponse
import com.zoffl.android.bot.gateway.settings.ScreenStatus
import com.zoffl.android.bot.handler.device.DeviceCommandHandler
import com.zoffl.android.bot.stateful.device.AdbConnection
import com.zoffl.android.bot.stateful.device.AdbConnectionState
import com.zoffl.android.bot.stateful.device.AdbInputLease
import com.zoffl.android.bot.stateful.device.AdbInputSession
import com.zoffl.android.bot.stateful.device.AdbSetupState
import com.zoffl.android.bot.stateful.device.AndroidAdbSetup
import com.zoffl.android.bot.stateful.device.AndroidDeviceControl
import com.zoffl.android.bot.stateful.device.DeviceControlLeases
import com.zoffl.android.bot.stateful.device.DeviceControlSetupState
import com.zoffl.android.bot.stateful.device.DeviceControlState
import com.zoffl.android.bot.stateful.readiness.Readiness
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
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DeviceControlContractTest {
    @Test
    fun registrationOwnsPolicyAndUnregisterRevokesItImmediately() = runTest {
        val fixture = Fixture(StandardTestDispatcher(testScheduler))
        val owner = fixture.control.register(DisplayPolicy.PhysicalAllowed)

        assertEquals(DisplayPolicy.PhysicalAllowed, fixture.control.ownerContext(owner).assertSuccess().policy)
        fixture.control.resume(owner, DisplayPolicy.VirtualOnly)
        assertEquals(DisplayPolicy.VirtualOnly, fixture.control.ownerContext(owner).assertSuccess().policy)

        fixture.control.unregister(owner)
        assertEquals("invalid_owner", fixture.control.ownerContext(owner).assertFailure().code)
        fixture.control.resume(owner, DisplayPolicy.PhysicalAllowed)
        assertEquals("invalid_owner", fixture.control.ownerContext(owner).assertFailure().code)
    }

    @Test
    fun unavailableCommandsIdentifyTheConversationNeedingSetup() = runTest {
        val fixture = Fixture(StandardTestDispatcher(testScheduler), connected = false)
        val owner = fixture.control.register(DisplayPolicy.PhysicalAllowed)
        assertEquals(Readiness.NotSetUp, fixture.control.state.value)

        assertEquals("disconnected", fixture.execute(owner).assertFailure().code)
        runCurrent()
        assertEquals(Readiness.Partial(DeviceControlSetupState(accessRequiredOwners = setOf(owner))), fixture.control.state.value)

        fixture.control.unregister(owner)
        runCurrent()
        assertEquals(Readiness.NotSetUp, fixture.control.state.value)
    }

    @Test
    fun reconnectingKeepsSetupReadyUntilAuthorizationIsRejected() = runTest {
        val fixture = Fixture(StandardTestDispatcher(testScheduler), autoConnect = true)
        val owner = fixture.control.register(DisplayPolicy.PhysicalAllowed)
        fixture.connectionState.value = AdbConnectionState.Disconnected(authorization = AdbAuthorization.Accepted)
        runCurrent()

        assertEquals(Readiness.Ready(DeviceControlState(connected = false)), fixture.control.state.value)
        assertEquals("adb_disconnected", fixture.execute(owner).assertFailure().code)

        fixture.connectionState.value = AdbConnectionState.Disconnected(authorization = AdbAuthorization.PairingRequired)
        runCurrent()

        assertEquals(Readiness.NotSetUp, fixture.control.state.value)
        assertEquals("disconnected", fixture.execute(owner).assertFailure().code)
        runCurrent()
        assertEquals(Readiness.Partial(DeviceControlSetupState(accessRequiredOwners = setOf(owner))), fixture.control.state.value)

        fixture.connectionState.value = AdbConnectionState.Connected(generation = 1)
        runCurrent()
        assertEquals(Readiness.Ready(DeviceControlState()), fixture.control.state.value)
        fixture.execute(owner).assertSuccess()
        fixture.control.unregister(owner)
    }

    @Test
    fun connectedStateReportsTheConversationLeaseAcrossCommands() = runTest {
        val fixture = Fixture(StandardTestDispatcher(testScheduler))
        val owner = fixture.control.register(DisplayPolicy.PhysicalAllowed)
        assertEquals(Readiness.Ready(DeviceControlState()), fixture.control.state.value)

        fixture.execute(owner).assertSuccess()
        runCurrent()
        assertEquals(Readiness.Ready(DeviceControlState(active = true)), fixture.control.state.value)

        fixture.control.finish(owner)
        runCurrent()
        assertEquals(Readiness.Ready(DeviceControlState()), fixture.control.state.value)
    }

    @Test
    fun anotherConversationCannotAcquireControlBetweenCommands() = runTest {
        val fixture = Fixture(StandardTestDispatcher(testScheduler))
        val first = fixture.control.register(DisplayPolicy.PhysicalAllowed)
        val second = fixture.control.register(DisplayPolicy.PhysicalAllowed)

        fixture.execute(first).assertSuccess()
        assertEquals("busy", fixture.execute(second).assertFailure().code)
        fixture.execute(first).assertSuccess()
        fixture.control.finish(first)
        fixture.execute(second).assertSuccess()

        assertEquals(listOf("$first:screenshot", "$first:screenshot", "$second:screenshot"), fixture.effects)
        fixture.control.unregister(second)
    }

    @Test
    fun overlappingCommandsFromTheSameConversationAreRejected() = runTest {
        val fixture = Fixture(StandardTestDispatcher(testScheduler))
        val entered = CompletableDeferred<Unit>()
        val complete = CompletableDeferred<Unit>()
        coEvery { fixture.backend.type(any(), any(), any(), any()) } coAnswers {
            entered.complete(Unit)
            complete.await()
            Result.Success(Unit)
        }
        val owner = fixture.control.register(DisplayPolicy.PhysicalAllowed)
        val first = async { fixture.execute(owner, "type", """{"value":"hello"}""") }
        entered.await()

        assertEquals("busy", fixture.execute(owner).assertFailure().code)
        complete.complete(Unit)
        first.await().assertSuccess()
        fixture.execute(owner).assertSuccess()
        fixture.control.unregister(owner)
    }

    @Test
    fun finishWaitsForCommandCleanupAndHiddenReleaseBeforeHandoff() = runTest {
        val fixture = Fixture(StandardTestDispatcher(testScheduler))
        val entered = CompletableDeferred<Unit>()
        val commandCleanup = CompletableDeferred<Unit>()
        val releaseEntered = CompletableDeferred<Unit>()
        val hiddenCleanup = CompletableDeferred<Unit>()
        coEvery { fixture.backend.type(any(), any(), any(), any()) } coAnswers {
            entered.complete(Unit)
            try { awaitCancellation() }
            finally { withContext(NonCancellable) { commandCleanup.await() } }
        }
        coEvery { fixture.hiddenApps.release(any()) } coAnswers {
            releaseEntered.complete(Unit)
            hiddenCleanup.await()
            Result.Success(Unit)
        }
        val first = fixture.control.register(DisplayPolicy.PhysicalAllowed)
        val second = fixture.control.register(DisplayPolicy.PhysicalAllowed)
        val command = async { fixture.execute(first, "type", """{"value":"hello"}""") }
        entered.await()

        val release = launch { fixture.control.finish(first) }
        val repeatedRelease = launch { fixture.control.finish(first) }
        runCurrent()
        fixture.control.resume(first)
        runCurrent()
        assertFalse(release.isCompleted)
        assertFalse(repeatedRelease.isCompleted)
        assertEquals("busy", fixture.execute(first).assertFailure().code)
        assertEquals("busy", fixture.execute(second).assertFailure().code)
        commandCleanup.complete(Unit)
        releaseEntered.await()
        assertFalse(release.isCompleted)
        assertEquals("busy", fixture.execute(second).assertFailure().code)
        hiddenCleanup.complete(Unit)
        release.join()
        repeatedRelease.join()
        command.join()

        fixture.execute(second).assertSuccess()
        fixture.control.unregister(second)
    }

    @Test
    fun stopCancelsControlAndOnlyANewMessageResumesThatConversation() = runTest {
        val fixture = Fixture(StandardTestDispatcher(testScheduler))
        val entered = CompletableDeferred<Unit>()
        coEvery { fixture.backend.type(any(), any(), any(), any()) } coAnswers {
            entered.complete(Unit)
            awaitCancellation()
        }
        val stopped = fixture.control.register(DisplayPolicy.PhysicalAllowed)
        val other = fixture.control.register(DisplayPolicy.PhysicalAllowed)
        val command = async { fixture.execute(stopped, "type", """{"value":"hello"}""") }
        entered.await()

        fixture.control.stop()
        runCurrent()
        assertTrue(command.isCompleted)
        assertEquals("cancelled", fixture.execute(stopped).assertFailure().code)
        fixture.execute(other).assertSuccess()
        fixture.control.finish(other)

        fixture.control.resume(stopped)
        fixture.execute(stopped).assertSuccess()
        fixture.control.unregister(stopped)
    }

    @Test
    fun callerCancellationKeepsCommandsExcludedUntilCleanupFinishes() = runTest {
        val fixture = Fixture(StandardTestDispatcher(testScheduler))
        val entered = CompletableDeferred<Unit>()
        val cleanup = CompletableDeferred<Unit>()
        coEvery { fixture.backend.type(any(), any(), any(), any()) } coAnswers {
            entered.complete(Unit)
            try { awaitCancellation() }
            finally { withContext(NonCancellable) { cleanup.await() } }
        }
        val owner = fixture.control.register(DisplayPolicy.PhysicalAllowed)
        val command = async { fixture.execute(owner, "type", """{"value":"hello"}""") }
        entered.await()

        command.cancel()
        runCurrent()
        assertEquals("busy", fixture.execute(owner).assertFailure().code)
        cleanup.complete(Unit)
        command.join()
        fixture.execute(owner).assertSuccess()
        fixture.control.unregister(owner)
    }

    @Test
    fun reconnectReturnsAConnectionErrorAndRetainsConversationOwnership() = runTest {
        val fixture = Fixture(StandardTestDispatcher(testScheduler))
        val entered = CompletableDeferred<Unit>()
        coEvery { fixture.backend.type(any(), any(), any(), any()) } coAnswers {
            entered.complete(Unit)
            awaitCancellation()
        }
        val owner = fixture.control.register(DisplayPolicy.PhysicalAllowed)
        val command = async { fixture.execute(owner, "type", """{"value":"hello"}""") }
        entered.await()

        fixture.connectionState.value = AdbConnectionState.Disconnected(generation = 1)
        fixture.connectionState.value = AdbConnectionState.Connected(generation = 2)
        runCurrent()

        assertEquals("adb_disconnected", command.await().assertFailure().code)
        val status = fixture.execute(owner, "status").assertSuccess() as DeviceResult.Status
        assertTrue(status.active)
        assertTrue(status.owned)
        val next = fixture.control.register(DisplayPolicy.PhysicalAllowed)
        assertEquals("busy", fixture.execute(next).assertFailure().code)
        fixture.execute(owner).assertSuccess()
        fixture.control.finish(owner)
        fixture.execute(next).assertSuccess()
        fixture.control.unregister(next)
    }

    @Test
    fun finishAfterReconnectWaitsForInvalidatedCommandCleanup() = runTest {
        val fixture = Fixture(StandardTestDispatcher(testScheduler))
        val entered = CompletableDeferred<Unit>()
        val cleanup = CompletableDeferred<Unit>()
        coEvery { fixture.backend.type(any(), any(), any(), any()) } coAnswers {
            entered.complete(Unit)
            try { awaitCancellation() }
            finally { withContext(NonCancellable) { cleanup.await() } }
        }
        val owner = fixture.control.register(DisplayPolicy.PhysicalAllowed)
        val next = fixture.control.register(DisplayPolicy.PhysicalAllowed)
        val command = async { fixture.execute(owner, "type", """{"value":"hello"}""") }
        entered.await()

        fixture.connectionState.value = AdbConnectionState.Connected(generation = 1)
        runCurrent()
        assertEquals("busy", fixture.execute(owner).assertFailure().code)
        val release = launch { fixture.control.finish(owner) }
        runCurrent()
        assertFalse(release.isCompleted)
        assertEquals("busy", fixture.execute(next).assertFailure().code)
        cleanup.complete(Unit)
        release.join()
        command.join()

        fixture.execute(next).assertSuccess()
        fixture.control.unregister(next)
    }

    @Test
    fun stopReleasesAnInvalidatedConversationAndRequiresResume() = runTest {
        val fixture = Fixture(StandardTestDispatcher(testScheduler))
        val owner = fixture.control.register(DisplayPolicy.PhysicalAllowed)
        val next = fixture.control.register(DisplayPolicy.PhysicalAllowed)
        fixture.execute(owner).assertSuccess()
        fixture.connectionState.value = AdbConnectionState.Connected(generation = 1)
        runCurrent()

        fixture.control.stop()
        runCurrent()

        assertEquals("cancelled", fixture.execute(owner).assertFailure().code)
        fixture.execute(next).assertSuccess()
        fixture.control.finish(next)
        fixture.control.resume(owner)
        fixture.execute(owner).assertSuccess()
        fixture.control.unregister(owner)
    }

    @Test
    fun statusReportsOwnershipWithoutExposingAnotherConversationsToken() = runTest {
        val fixture = Fixture(StandardTestDispatcher(testScheduler))
        val physical = fixture.control.register(DisplayPolicy.PhysicalAllowed)
        val virtual = fixture.control.register(DisplayPolicy.VirtualOnly)
        fixture.execute(physical).assertSuccess()

        val status = fixture.execute(virtual, "status").assertSuccess() as DeviceResult.Status

        assertTrue(status.active)
        assertFalse(status.owned)
        assertFalse(encodeDeviceResponse("status", Result.Success(status)).contains(physical))
        assertTrue((fixture.execute(physical, "status").assertSuccess() as DeviceResult.Status).owned)
        fixture.control.unregister(physical)
        fixture.control.unregister(virtual)
    }

    @Test
    fun statusAndReleaseWorkWithoutAConnectedBackend() = runTest {
        val fixture = Fixture(StandardTestDispatcher(testScheduler), connected = false)
        val owner = fixture.control.register(DisplayPolicy.PhysicalAllowed)

        val status = fixture.execute(owner, "status").assertSuccess() as DeviceResult.Status
        assertFalse(status.connected)
        fixture.execute(owner, "release").assertSuccess()

        assertTrue(fixture.effects.isEmpty())
        fixture.control.unregister(owner)
    }

    @Test
    fun aBatchStopsAtItsFirstFailedAction() = runTest {
        val fixture = Fixture(StandardTestDispatcher(testScheduler))
        val owner = fixture.control.register(DisplayPolicy.PhysicalAllowed)
        coEvery { fixture.backend.type(owner, any(), any(), any()) } returns Result.Failure(DeviceError("input_failed", "Input failed."))

        val result = fixture.execute(owner, "batch", """{"actions":[{"command":"press","args":{"action":"back"}},{"command":"type","args":{"value":"hello"}},{"command":"screenshot"}]}""")

        assertEquals("input_failed", result.assertFailure().code)
        assertEquals(listOf("$owner:press"), fixture.effects)
        coVerify(exactly = 0) { fixture.backend.screenshot(owner, any()) }
        fixture.control.unregister(owner)
    }

    @Test
    fun explicitIdleAndScreenshotActionsReturnResultsInOrder() = runTest {
        val fixture = Fixture(StandardTestDispatcher(testScheduler))
        val owner = fixture.control.register(DisplayPolicy.PhysicalAllowed)

        val result = fixture.execute(owner, "batch", """{"actions":[{"command":"press","args":{"action":"back"}},{"command":"wait","args":{"idle":true,"quietMs":300}},{"command":"screenshot"}]}""").assertSuccess() as DeviceResult.BatchResults

        assertEquals(listOf("$owner:press", "$owner:wait", "$owner:screenshot"), fixture.effects)
        assertEquals(listOf("press", "wait", "screenshot"), result.entries.map { it.command })
        assertTrue(result.entries.last().result is DeviceResult.Captured)
        fixture.control.unregister(owner)
    }

    @Test
    fun malformedBatchTimeoutsAreRejectedBeforeAnyActionRuns() = runTest {
        val fixture = Fixture(StandardTestDispatcher(testScheduler))
        val owner = fixture.control.register(DisplayPolicy.PhysicalAllowed)
        for (timeout in listOf("\"100\"", "1.5", "null", "true", "{}", "0", "120001")) {
            val args = """{"actions":[{"command":"press","args":{"action":"back"}},{"command":"screenshot","timeoutMs":$timeout}]}"""

            assertEquals("invalid_arguments", fixture.execute(owner, "batch", args).assertFailure().code)
            assertTrue(fixture.effects.isEmpty())
        }
        fixture.execute(owner).assertSuccess()
        fixture.control.unregister(owner)
    }

    @Test
    fun cancellingAScheduledIntentReleasesItsTemporaryConversation() = runTest {
        val fixture = Fixture(StandardTestDispatcher(testScheduler))
        val entered = CompletableDeferred<Pair<String, DisplayPolicy>>()
        coEvery { fixture.backend.launchIntent(any(), any(), any(), any()) } coAnswers {
            entered.complete(firstArg<String>() to secondArg<DisplayPolicy>())
            awaitCancellation()
        }
        val scheduled = async {
            fixture.control.launchScheduledIntent(IntentLaunchSpec(packageName = "example.app"))
        }
        val (scheduledOwner, scheduledPolicy) = entered.await()
        assertEquals(DisplayPolicy.VirtualOnly, scheduledPolicy)
        assertEquals(DisplayPolicy.VirtualOnly, fixture.control.ownerContext(scheduledOwner).assertSuccess().policy)

        scheduled.cancel()
        scheduled.join()

        assertEquals("invalid_owner", fixture.control.ownerContext(scheduledOwner).assertFailure().code)
        val next = fixture.control.register(DisplayPolicy.PhysicalAllowed)
        fixture.execute(next).assertSuccess()
        fixture.control.unregister(next)
    }

    private class Fixture(dispatcher: CoroutineDispatcher, connected: Boolean = true, autoConnect: Boolean = false) {
        val connectionState = MutableStateFlow<AdbConnectionState>(
            if (connected) AdbConnectionState.Connected(generation = 0) else AdbConnectionState.Disconnected(generation = 0),
        )
        val effects = mutableListOf<String>()
        val hiddenApps = mockk<HiddenApps>(relaxUnitFun = true) {
            every { resolveDisplay(any(), any()) } returns Result.Success(ActionDisplay.Physical)
            coEvery { release(any()) } returns Result.Success(Unit)
        }
        val backend = mockk<DeviceAdbBackend> {
            every { forget(any()) } returns Unit
            coEvery { launchIntent(any(), any(), any(), any()) } coAnswers {
                effects += "${firstArg<String>()}:intent"
                Result.Success(LaunchResult(true))
            }
            coEvery { screenshot(any(), any()) } coAnswers {
                effects += "${firstArg<String>()}:screenshot"
                Result.Success(ScreenshotResult("shot", 0, 0, "/p.png", 10, 10, 10, 10, 1.0, 1.0))
            }
            coEvery { type(any(), any(), any(), any()) } coAnswers {
                effects += "${firstArg<String>()}:type"
                Result.Success(Unit)
            }
            coEvery { press(any(), any(), any()) } coAnswers {
                effects += "${firstArg<String>()}:press"
                Result.Success(Unit)
            }
            coEvery { waitForIdle(any(), any(), any()) } coAnswers {
                effects += "${firstArg<String>()}:wait"
                Result.Success(Unit)
            }
        }
        private val connection = mockk<AdbConnection> {
            every { state } returns connectionState.asStateFlow()
        }
        private val setupState = MutableStateFlow(AdbSetupState(enabled = autoConnect))
        private val setup = mockk<AndroidAdbSetup> {
            every { state } returns setupState.asStateFlow()
        }
        private val credentials = mockk<ScreenCredentials> {
            coEvery { requireUnlocked(any()) } returns Result.Success(Unit)
        }
        private val inputSession = mockk<AdbInputSession>(relaxUnitFun = true) {
            every { beginLease(any()) } returns AdbInputLease("lease", Long.MAX_VALUE)
        }
        private val dispatchers = mockDispatchers(dispatcher)
        val control = AndroidDeviceControl(
            connection,
            setup,
            hiddenApps,
            backend,
            inputSession,
            credentials,
            DeviceControlLeases(),
            dispatchers,
        )
        private val socketGateway = mockk<DeviceSocketGateway> { every { events } returns emptyFlow() }
        private val router = DeviceCommandHandler(mockk(), mockk(), mockk(), mockk(), control, hiddenApps, mockAppAnalytics(), socketGateway, dispatchers)

        suspend fun execute(owner: String, command: String = "screenshot", args: String = "{}") =
            when (val decoded = decodeDeviceRequest("""{"id":"request","owner":"$owner","command":"$command","args":$args,"timeoutMs":120000}""")) {
                is Result.Failure -> Result.Failure(decoded.error.error)
                is Result.Success -> router.execute(decoded.value)
            }
    }
}
