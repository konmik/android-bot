package com.zoffl.mybot.device

import com.zoffl.mybot.gateway.device.ActionDisplay
import com.zoffl.mybot.gateway.device.DeviceAction
import com.zoffl.mybot.gateway.device.DeviceAdbBackend
import com.zoffl.mybot.gateway.device.DeviceError
import com.zoffl.mybot.gateway.device.DeviceRequest
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.gateway.device.HiddenApps
import com.zoffl.mybot.gateway.settings.ScreenStatus
import com.zoffl.mybot.service.device.DeviceCommandRouter
import com.zoffl.mybot.stateful.device.AdbConnection
import com.zoffl.mybot.stateful.device.AdbConnectionState
import com.zoffl.mybot.gateway.device.AdbAuthorization
import com.zoffl.mybot.stateful.device.AdbSetupState
import com.zoffl.mybot.stateful.device.AndroidAdbSetup
import com.zoffl.mybot.stateful.device.AndroidDeviceControl
import com.zoffl.mybot.stateful.device.DeviceControlSetupState
import com.zoffl.mybot.stateful.device.DeviceControlState
import com.zoffl.mybot.stateful.readiness.Readiness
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
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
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

        assertEquals(DisplayPolicy.PhysicalAllowed, fixture.control.displayPolicy(owner).assertSuccess())
        fixture.control.resume(owner, DisplayPolicy.VirtualOnly)
        assertEquals(DisplayPolicy.VirtualOnly, fixture.control.displayPolicy(owner).assertSuccess())

        val closed = fixture.control.unregister(owner)
        assertEquals("invalid_owner", fixture.control.displayPolicy(owner).assertFailure().code)
        fixture.control.resume(owner, DisplayPolicy.PhysicalAllowed)
        assertEquals("invalid_owner", fixture.control.displayPolicy(owner).assertFailure().code)
        closed.join()
    }

    @Test
    fun unavailableCommandsIdentifyTheConversationNeedingSetup() = runTest {
        val fixture = Fixture(StandardTestDispatcher(testScheduler), connected = false)
        val owner = fixture.control.register(DisplayPolicy.PhysicalAllowed)
        assertEquals(Readiness.NotSetUp, fixture.control.state.value)

        assertEquals("disconnected", fixture.execute(owner).assertFailure().code)
        runCurrent()
        assertEquals(Readiness.Partial(DeviceControlSetupState(accessRequiredOwners = setOf(owner))), fixture.control.state.value)

        fixture.control.unregister(owner).join()
        runCurrent()
        assertEquals(Readiness.NotSetUp, fixture.control.state.value)
    }

    @Test
    fun reconnectingKeepsSetupReadyUntilAuthorizationIsRejected() = runTest {
        val fixture = Fixture(StandardTestDispatcher(testScheduler), autoConnect = true)
        val owner = fixture.control.register(DisplayPolicy.PhysicalAllowed)
        fixture.connectionState.value = AdbConnectionState(authorization = AdbAuthorization.Accepted)
        runCurrent()

        assertEquals(Readiness.Ready(DeviceControlState(connected = false)), fixture.control.state.value)
        assertEquals("adb_disconnected", fixture.execute(owner).assertFailure().code)

        fixture.connectionState.value = AdbConnectionState(authorization = AdbAuthorization.PairingRequired)
        runCurrent()

        assertEquals(Readiness.NotSetUp, fixture.control.state.value)
        assertEquals("disconnected", fixture.execute(owner).assertFailure().code)
        runCurrent()
        assertEquals(Readiness.Partial(DeviceControlSetupState(accessRequiredOwners = setOf(owner))), fixture.control.state.value)

        fixture.connectionState.value = AdbConnectionState(connected = true, generation = 1, authorization = AdbAuthorization.Accepted)
        runCurrent()
        assertEquals(Readiness.Ready(DeviceControlState()), fixture.control.state.value)
        fixture.execute(owner).assertSuccess()
        fixture.control.unregister(owner).join()
    }

    @Test
    fun connectedStateReportsTheConversationLeaseAcrossCommands() = runTest {
        val fixture = Fixture(StandardTestDispatcher(testScheduler))
        val owner = fixture.control.register(DisplayPolicy.PhysicalAllowed)
        assertEquals(Readiness.Ready(DeviceControlState()), fixture.control.state.value)

        fixture.execute(owner).assertSuccess()
        runCurrent()
        assertEquals(Readiness.Ready(DeviceControlState(active = true)), fixture.control.state.value)

        fixture.control.finish(owner).join()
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
        fixture.control.finish(first).join()
        fixture.execute(second).assertSuccess()

        assertEquals(listOf("$first:screenshot", "$first:screenshot", "$second:screenshot"), fixture.effects)
        fixture.control.unregister(second).join()
    }

    @Test
    fun overlappingCommandsFromTheSameConversationAreRejected() = runTest {
        val fixture = Fixture(StandardTestDispatcher(testScheduler))
        val entered = CompletableDeferred<Unit>()
        val complete = CompletableDeferred<Unit>()
        coEvery { fixture.backend.execute(any(), any(), any(), DeviceAction.Type, any()) } coAnswers {
            entered.complete(Unit)
            complete.await()
            Result.Success(buildJsonObject { put("typed", true) })
        }
        val owner = fixture.control.register(DisplayPolicy.PhysicalAllowed)
        val first = async { fixture.execute(owner, "type", """{"value":"hello"}""") }
        entered.await()

        assertEquals("busy", fixture.execute(owner).assertFailure().code)
        complete.complete(Unit)
        first.await().assertSuccess()
        fixture.execute(owner).assertSuccess()
        fixture.control.unregister(owner).join()
    }

    @Test
    fun finishWaitsForCommandCleanupAndHiddenReleaseBeforeHandoff() = runTest {
        val fixture = Fixture(StandardTestDispatcher(testScheduler))
        val entered = CompletableDeferred<Unit>()
        val commandCleanup = CompletableDeferred<Unit>()
        val releaseEntered = CompletableDeferred<Unit>()
        val hiddenCleanup = CompletableDeferred<Unit>()
        coEvery { fixture.backend.execute(any(), any(), any(), DeviceAction.Type, any()) } coAnswers {
            entered.complete(Unit)
            try { awaitCancellation() }
            finally { withContext(NonCancellable) { commandCleanup.await() } }
        }
        coEvery { fixture.hiddenApps.release(any()) } coAnswers {
            releaseEntered.complete(Unit)
            hiddenCleanup.await()
        }
        val first = fixture.control.register(DisplayPolicy.PhysicalAllowed)
        val second = fixture.control.register(DisplayPolicy.PhysicalAllowed)
        val command = async { fixture.execute(first, "type", """{"value":"hello"}""") }
        entered.await()

        val release = fixture.control.finish(first)
        val repeatedRelease = fixture.control.finish(first)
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
        fixture.control.unregister(second).join()
    }

    @Test
    fun stopCancelsControlAndOnlyANewMessageResumesThatConversation() = runTest {
        val fixture = Fixture(StandardTestDispatcher(testScheduler))
        val entered = CompletableDeferred<Unit>()
        coEvery { fixture.backend.execute(any(), any(), any(), DeviceAction.Type, any()) } coAnswers {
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
        fixture.control.finish(other).join()

        fixture.control.resume(stopped)
        fixture.execute(stopped).assertSuccess()
        fixture.control.unregister(stopped).join()
    }

    @Test
    fun callerCancellationKeepsCommandsExcludedUntilCleanupFinishes() = runTest {
        val fixture = Fixture(StandardTestDispatcher(testScheduler))
        val entered = CompletableDeferred<Unit>()
        val cleanup = CompletableDeferred<Unit>()
        coEvery { fixture.backend.execute(any(), any(), any(), DeviceAction.Type, any()) } coAnswers {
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
        fixture.control.unregister(owner).join()
    }

    @Test
    fun reconnectReturnsAConnectionErrorAndRetainsConversationOwnership() = runTest {
        val fixture = Fixture(StandardTestDispatcher(testScheduler))
        val entered = CompletableDeferred<Unit>()
        coEvery { fixture.backend.execute(any(), any(), any(), DeviceAction.Type, any()) } coAnswers {
            entered.complete(Unit)
            awaitCancellation()
        }
        val owner = fixture.control.register(DisplayPolicy.PhysicalAllowed)
        val command = async { fixture.execute(owner, "type", """{"value":"hello"}""") }
        entered.await()

        fixture.connectionState.value = AdbConnectionState(connected = false, generation = 1)
        fixture.connectionState.value = AdbConnectionState(connected = true, generation = 2)
        runCurrent()

        assertEquals("adb_disconnected", command.await().assertFailure().code)
        val status = fixture.execute(owner, "status").assertSuccess().jsonObject
        assertTrue(status.getValue("active").jsonPrimitive.boolean)
        assertTrue(status.getValue("owned").jsonPrimitive.boolean)
        val next = fixture.control.register(DisplayPolicy.PhysicalAllowed)
        assertEquals("busy", fixture.execute(next).assertFailure().code)
        fixture.execute(owner).assertSuccess()
        fixture.control.finish(owner).join()
        fixture.execute(next).assertSuccess()
        fixture.control.unregister(next).join()
    }

    @Test
    fun finishAfterReconnectWaitsForInvalidatedCommandCleanup() = runTest {
        val fixture = Fixture(StandardTestDispatcher(testScheduler))
        val entered = CompletableDeferred<Unit>()
        val cleanup = CompletableDeferred<Unit>()
        coEvery { fixture.backend.execute(any(), any(), any(), DeviceAction.Type, any()) } coAnswers {
            entered.complete(Unit)
            try { awaitCancellation() }
            finally { withContext(NonCancellable) { cleanup.await() } }
        }
        val owner = fixture.control.register(DisplayPolicy.PhysicalAllowed)
        val next = fixture.control.register(DisplayPolicy.PhysicalAllowed)
        val command = async { fixture.execute(owner, "type", """{"value":"hello"}""") }
        entered.await()

        fixture.connectionState.value = AdbConnectionState(connected = true, generation = 1)
        runCurrent()
        assertEquals("busy", fixture.execute(owner).assertFailure().code)
        val release = fixture.control.finish(owner)
        runCurrent()
        assertFalse(release.isCompleted)
        assertEquals("busy", fixture.execute(next).assertFailure().code)
        cleanup.complete(Unit)
        release.join()
        command.join()

        fixture.execute(next).assertSuccess()
        fixture.control.unregister(next).join()
    }

    @Test
    fun stopReleasesAnInvalidatedConversationAndRequiresResume() = runTest {
        val fixture = Fixture(StandardTestDispatcher(testScheduler))
        val owner = fixture.control.register(DisplayPolicy.PhysicalAllowed)
        val next = fixture.control.register(DisplayPolicy.PhysicalAllowed)
        fixture.execute(owner).assertSuccess()
        fixture.connectionState.value = AdbConnectionState(connected = true, generation = 1)
        runCurrent()

        fixture.control.stop()
        runCurrent()

        assertEquals("cancelled", fixture.execute(owner).assertFailure().code)
        fixture.execute(next).assertSuccess()
        fixture.control.finish(next).join()
        fixture.control.resume(owner)
        fixture.execute(owner).assertSuccess()
        fixture.control.unregister(owner).join()
    }

    @Test
    fun statusReportsOwnershipWithoutExposingAnotherConversationsToken() = runTest {
        val fixture = Fixture(StandardTestDispatcher(testScheduler))
        val physical = fixture.control.register(DisplayPolicy.PhysicalAllowed)
        val virtual = fixture.control.register(DisplayPolicy.VirtualOnly)
        fixture.execute(physical).assertSuccess()

        val status = fixture.execute(virtual, "status").assertSuccess().jsonObject

        assertTrue(status.getValue("active").jsonPrimitive.boolean)
        assertFalse(status.getValue("owned").jsonPrimitive.boolean)
        assertFalse(status.toString().contains(physical))
        assertTrue(fixture.execute(physical, "status").assertSuccess().jsonObject.getValue("owned").jsonPrimitive.boolean)
        fixture.control.unregister(physical).join()
        fixture.control.unregister(virtual).join()
    }

    @Test
    fun statusAndReleaseWorkWithoutAConnectedBackend() = runTest {
        val fixture = Fixture(StandardTestDispatcher(testScheduler), connected = false)
        val owner = fixture.control.register(DisplayPolicy.PhysicalAllowed)

        val status = fixture.execute(owner, "status").assertSuccess().jsonObject
        assertFalse(status.getValue("connected").jsonPrimitive.boolean)
        fixture.execute(owner, "release").assertSuccess()

        coVerify(exactly = 0) { fixture.backend.execute(any(), any(), any(), any(), any()) }
        fixture.control.unregister(owner).join()
    }

    @Test
    fun aBatchStopsAtItsFirstFailedAction() = runTest {
        val fixture = Fixture(StandardTestDispatcher(testScheduler))
        val owner = fixture.control.register(DisplayPolicy.PhysicalAllowed)
        coEvery { fixture.backend.execute(owner, any(), any(), DeviceAction.Type, any()) } returns Result.Failure(DeviceError("input_failed", "Input failed."))

        val result = fixture.execute(owner, "batch", """{"actions":[{"command":"press","args":{"action":"back"}},{"command":"type","args":{"value":"hello"}},{"command":"screenshot"}]}""")

        assertEquals("input_failed", result.assertFailure().code)
        assertEquals(listOf("$owner:press"), fixture.effects)
        coVerify(exactly = 0) { fixture.backend.execute(owner, any(), any(), DeviceAction.Screenshot, any()) }
        fixture.control.unregister(owner).join()
    }

    @Test
    fun explicitIdleAndScreenshotActionsReturnResultsInOrder() = runTest {
        val fixture = Fixture(StandardTestDispatcher(testScheduler))
        val owner = fixture.control.register(DisplayPolicy.PhysicalAllowed)

        val result = fixture.execute(owner, "batch", """{"actions":[{"command":"press","args":{"action":"back"}},{"command":"wait","args":{"idle":true,"quietMs":300}},{"command":"screenshot"}]}""").assertSuccess().jsonObject

        assertEquals(listOf("$owner:press", "$owner:wait", "$owner:screenshot"), fixture.effects)
        assertEquals(listOf("press", "wait", "screenshot"), result.getValue("results").jsonArray.map { it.jsonObject.getValue("command").jsonPrimitive.content })
        assertEquals("screenshot", result.getValue("results").jsonArray.last().jsonObject.getValue("result").jsonObject.getValue("performed").jsonPrimitive.content)
        fixture.control.unregister(owner).join()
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
        fixture.control.unregister(owner).join()
    }

    @Test
    fun cancellingAScheduledIntentReleasesItsTemporaryConversation() = runTest {
        val fixture = Fixture(StandardTestDispatcher(testScheduler))
        val entered = CompletableDeferred<Pair<String, DisplayPolicy>>()
        coEvery { fixture.backend.execute(any(), any(), any(), DeviceAction.Intent, any()) } coAnswers {
            entered.complete(firstArg<String>() to secondArg<DisplayPolicy>())
            awaitCancellation()
        }
        val scheduled = async {
            fixture.control.scheduledIntent(buildJsonObject { put("package", "example.app") })
        }
        val (scheduledOwner, scheduledPolicy) = entered.await()
        assertEquals(DisplayPolicy.VirtualOnly, scheduledPolicy)
        assertEquals(DisplayPolicy.VirtualOnly, fixture.control.displayPolicy(scheduledOwner).assertSuccess())

        scheduled.cancel()
        scheduled.join()

        assertEquals("invalid_owner", fixture.control.displayPolicy(scheduledOwner).assertFailure().code)
        val next = fixture.control.register(DisplayPolicy.PhysicalAllowed)
        fixture.execute(next).assertSuccess()
        fixture.control.unregister(next).join()
    }

    private class Fixture(dispatcher: CoroutineDispatcher, connected: Boolean = true, autoConnect: Boolean = false) {
        val connectionState = MutableStateFlow(AdbConnectionState(connected = connected))
        val effects = mutableListOf<String>()
        val hiddenApps = mockk<HiddenApps>(relaxUnitFun = true) {
            every { resolveDisplay(any(), any()) } returns Result.Success(ActionDisplay.Physical)
            coEvery { release(any()) } returns Unit
        }
        val backend = mockk<DeviceAdbBackend> {
            every { forget(any()) } returns Unit
            coEvery { execute(any(), any(), any(), any(), any()) } coAnswers {
                val owner = firstArg<String>()
                val action = arg<DeviceAction>(3)
                effects += "$owner:${action.command}"
                Result.Success(buildJsonObject { put("performed", action.command) })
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
            coEvery { requireReady() } returns Result.Success(Unit)
        }
        private val screen = mockk<ScreenStatus> {
            every { unlocked() } returns true
        }
        val control = AndroidDeviceControl(connection, setup, hiddenApps, backend, credentials, screen, dispatcher)
        private val router = DeviceCommandRouter(mockk(), mockk(), mockk(), mockk(), mockk(), mockk(), mockk(), control, hiddenApps)

        suspend fun execute(owner: String, command: String = "screenshot", args: String = "{}") =
            router.execute(DeviceRequest("request", owner, command, Json.parseToJsonElement(args).jsonObject, timeoutMs = 120_000))
    }
}
