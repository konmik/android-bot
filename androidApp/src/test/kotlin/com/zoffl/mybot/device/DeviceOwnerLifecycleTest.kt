package com.zoffl.mybot.device

import io.mockk.every
import io.mockk.coEvery
import io.mockk.mockk
import com.zoffl.mybot.DeviceTestOwners
import com.zoffl.mybot.stateful.readiness.Readiness
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.assertFailure
import com.zoffl.mybot.util.assertSuccess
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import com.zoffl.mybot.gateway.device.DeviceRequest
import com.zoffl.mybot.gateway.device.DisplayPolicy
import com.zoffl.mybot.gateway.device.DeviceAdbBackend
import com.zoffl.mybot.gateway.device.DeviceError
import com.zoffl.mybot.stateful.device.DeviceControlState
import com.zoffl.mybot.stateful.device.DeviceControlSetupState
import com.zoffl.mybot.stateful.device.DeviceOwnerPolicies

@OptIn(ExperimentalCoroutinesApi::class)
class DeviceOwnerLifecycleTest {
    @Test
    fun scheduledLaunchTimeoutDoesNotRunItsAdmissionOrBackend() = runTest {
        val control = DeviceTestOwners(StandardTestDispatcher(testScheduler)).deviceControl
        var admitted = false
        val failure = control.scheduledIntent(buildJsonObject {}) {
            admitted = true
            Result.Success(Unit)
        }.assertFailure()
        assertEquals("disconnected", failure.code)
        assertFalse(admitted)
        assertEquals(15_000L, testScheduler.currentTime)
        assertEquals(Readiness.NotSetUp, control.state.value)
    }

    @Test
    fun rejectedScheduledLaunchDoesNotCallTheBackendAndLeavesControlAvailable() = runTest {
        val control = DeviceTestOwners(StandardTestDispatcher(testScheduler)).deviceControl
        var executions = 0
        val backend = mockk<DeviceAdbBackend> {
            every { forget(any<String>()) } returns Unit
            coEvery { execute(any(), any(), any()) } coAnswers {
                val command = secondArg<String>()
                val args = thirdArg<JsonObject>()
                executions++
                return@coAnswers Result.Success(buildJsonObject {})
            }
        }
        control.attach(backend)
        try {
            val rejected = DeviceError("cancelled", "The scheduled occurrence was removed.")
            assertEquals(rejected, control.scheduledIntent(buildJsonObject {}) { Result.Failure(rejected) }.assertFailure())
            runCurrent()
            assertEquals(0, executions)
            assertEquals(Readiness.Ready(DeviceControlState()), control.state.value)
            control.scheduledIntent(buildJsonObject { put("package", "example.app") }) { Result.Success(Unit) }.assertSuccess()
            assertEquals(1, executions)
        } finally { control.detach(backend); runCurrent() }
    }

    @Test
    fun stoppingAnActiveOwnerCancelsItsCommandAndResumingPermitsRetry() = runTest {
        val control = DeviceTestOwners(StandardTestDispatcher(testScheduler)).deviceControl
        val entered = CompletableDeferred<Unit>()
        var cancelled = false
        var executions = 0
        val backend = mockk<DeviceAdbBackend> {
            every { forget(any<String>()) } returns Unit
            coEvery { execute(any(), any(), any()) } coAnswers {
                val command = secondArg<String>()
                val args = thirdArg<JsonObject>()
                if (++executions == 1) {
                    entered.complete(Unit)
                    try { awaitCancellation() } finally { cancelled = true }
                }
                return@coAnswers Result.Success(buildJsonObject {})
            }
        }
        control.attach(backend)
        val first = control.register(DisplayPolicy.PhysicalAllowed)
        val second = control.register(DisplayPolicy.PhysicalAllowed)
        try {
            val running = launch { control.execute(DeviceRequest("running", first, "screenshot")).assertSuccess() }
            entered.await()
            assertEquals("busy", control.execute(DeviceRequest("other-owner", second, "screenshot")).assertFailure().code)
            assertEquals("busy", control.execute(DeviceRequest("same-owner", first, "screenshot")).assertFailure().code)
            val status = control.execute(DeviceRequest("status", second, "status")).assertSuccess().jsonObject
            assertEquals("true", status.getValue("busy").jsonPrimitive.content)
            assertEquals("false", status.getValue("held").jsonPrimitive.content)
            control.stop()
            running.join()
            runCurrent()
            assertTrue(cancelled)
            assertEquals(Readiness.Ready(DeviceControlState()), control.state.value)
            assertEquals("stopped", control.execute(DeviceRequest("stopped", first, "screenshot")).assertFailure().code)
            control.stop()
            control.resume(first)
            control.execute(DeviceRequest("retried", first, "screenshot")).assertSuccess()
            assertEquals(2, executions)
        } finally {
            control.unregister(first).join()
            control.unregister(second).join()
            control.detach(backend)
        }
    }

    @Test
    fun detachingAnUnrelatedBackendKeepsTheCurrentBackendAvailable() = runTest {
        val control = DeviceTestOwners(StandardTestDispatcher(testScheduler)).deviceControl
        var executions = 0
        val backend = mockk<DeviceAdbBackend> {
            every { forget(any<String>()) } returns Unit
            coEvery { execute(any(), any(), any()) } coAnswers {
                val command = secondArg<String>()
                val args = thirdArg<JsonObject>()
                executions++
                return@coAnswers Result.Success(buildJsonObject {})
            }
        }
        val unrelated = mockk<DeviceAdbBackend> {
            every { forget(any<String>()) } returns Unit
            coEvery { execute(any(), any(), any()) } coAnswers {
                val command = secondArg<String>()
                val args = thirdArg<JsonObject>()
                throw AssertionError("The unrelated backend must not receive a command")
            }
        }
        control.attach(backend)
        val owner = control.register(DisplayPolicy.PhysicalAllowed)
        try {
            control.detach(unrelated)
            control.execute(DeviceRequest("retained", owner, "screenshot")).assertSuccess()
            assertEquals(1, executions)
            control.detach(backend)
            assertEquals("disconnected", control.execute(DeviceRequest("detached", owner, "screenshot")).assertFailure().code)
        } finally { control.unregister(owner).join() }
    }

    @Test
    fun losingTheBackendCancelsItsActiveCommandAndAllowsAReplacementToServeTheOwner() = runTest {
        val control = DeviceTestOwners(StandardTestDispatcher(testScheduler)).deviceControl
        val entered = CompletableDeferred<Unit>()
        var cancelled = false
        var executions = 0
        val backend = mockk<DeviceAdbBackend> {
            every { forget(any<String>()) } returns Unit
            coEvery { execute(any(), any(), any()) } coAnswers {
                val command = secondArg<String>()
                val args = thirdArg<JsonObject>()
                if (++executions == 1) {
                    entered.complete(Unit)
                    try { awaitCancellation() } finally { cancelled = true }
                }
                return@coAnswers Result.Success(buildJsonObject {})
            }
        }
        control.attach(backend)
        val owner = control.register(DisplayPolicy.PhysicalAllowed)
        try {
            val running = launch { control.execute(DeviceRequest("interrupted", owner, "screenshot")).assertSuccess() }
            entered.await()
            control.detach(backend)
            assertEquals(Readiness.Partial(DeviceControlSetupState(active = true)), control.state.value)
            running.join()
            assertTrue(cancelled)
            assertEquals(Readiness.NotSetUp, control.state.value)
            control.attach(backend)
            control.execute(DeviceRequest("recovered", owner, "screenshot")).assertSuccess()
            assertEquals(2, executions)
        } finally {
            control.unregister(owner).join()
            control.detach(backend)
        }
    }

    @Test
    fun policyUpdatesPublishImmutableSnapshotsAndCannotReviveRemovedOwners() {
        val policies = DeviceOwnerPolicies()
        val first = policies.register(DisplayPolicy.VirtualOnly)
        val second = policies.register(DisplayPolicy.PhysicalAllowed)
        val original = policies.state.value
        policies.update(first, DisplayPolicy.PhysicalAllowed)
        assertEquals(DisplayPolicy.VirtualOnly, original.owners[first])
        assertEquals(DisplayPolicy.PhysicalAllowed, policies.policy(first).assertSuccess())
        policies.remove(first)
        val removed = policies.state.value
        policies.update(first, DisplayPolicy.VirtualOnly)
        assertEquals("invalid_owner", policies.policy(first).assertFailure().code)
        assertEquals(mapOf(second to DisplayPolicy.PhysicalAllowed), removed.owners)
        assertEquals(removed, policies.state.value)
        assertEquals(DisplayPolicy.PhysicalAllowed, policies.policy(second).assertSuccess())
    }

    @Test
    fun removingOneDisconnectedOwnerPreservesTheOtherOwnersSetupRequest() = runTest {
        val control = DeviceTestOwners(StandardTestDispatcher(testScheduler)).deviceControl
        val first = control.register(DisplayPolicy.VirtualOnly)
        val second = control.register(DisplayPolicy.PhysicalAllowed)
        try {
            for (owner in listOf(first, second)) {
                assertEquals("disconnected", control.execute(DeviceRequest(owner, owner, "screenshot")).assertFailure().code)
            }
            assertEquals(Readiness.Partial(DeviceControlSetupState(accessRequiredOwners = setOf(first, second))), control.state.value)
            control.unregister(first).join()
            assertEquals(Readiness.Partial(DeviceControlSetupState(accessRequiredOwners = setOf(second))), control.state.value)
            control.resume(first, DisplayPolicy.PhysicalAllowed)
            assertEquals("invalid_owner", control.displayPolicy(first).assertFailure().code)
            assertEquals("invalid_owner", control.execute(DeviceRequest("retired", first, "status")).assertFailure().code)
            val status = control.execute(DeviceRequest("remaining", second, "status")).assertSuccess().jsonObject
            assertEquals("false", status.getValue("connected").jsonPrimitive.content)
            assertEquals("false", status.getValue("active").jsonPrimitive.content)
            assertEquals("false", status.getValue("stopped").jsonPrimitive.content)
            control.unregister(second).join()
            assertEquals(Readiness.NotSetUp, control.state.value)
        } finally { control.unregister(first).join(); control.unregister(second).join() }
    }
}
