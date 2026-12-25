package com.zoffl.android.bot

import android.app.Application
import android.os.SystemClock
import com.zoffl.android.bot.fixtures.mockAdbConnection
import com.zoffl.android.bot.fixtures.mockDispatchers
import com.zoffl.android.bot.gateway.device.DisplayPolicy
import com.zoffl.android.bot.result.assertFailure
import com.zoffl.android.bot.result.assertSuccess
import com.zoffl.android.bot.stateful.chat.ConversationDeviceLease
import com.zoffl.android.bot.stateful.chat.ConversationDeviceLeaseState
import com.zoffl.android.bot.stateful.chat.ConversationLeasePhase
import com.zoffl.android.bot.stateful.chat.ConversationOrigin
import com.zoffl.android.bot.stateful.chat.displayPolicy
import com.zoffl.android.bot.stateful.chat.leaseRequiresAccess
import com.zoffl.android.bot.stateful.device.ActiveInputOperation
import com.zoffl.android.bot.stateful.device.AdbConnectionState
import com.zoffl.android.bot.stateful.device.AdbInputMethodState
import com.zoffl.android.bot.stateful.device.AdbInputReply
import com.zoffl.android.bot.stateful.device.AdbInputSession
import com.zoffl.android.bot.stateful.device.AndroidDeviceControl
import com.zoffl.android.bot.stateful.device.DeviceControlSetupState
import com.zoffl.android.bot.stateful.device.DeviceControlState
import com.zoffl.android.bot.stateful.device.DeviceState
import com.zoffl.android.bot.stateful.device.activeOperationId
import com.zoffl.android.bot.stateful.device.generation
import com.zoffl.android.bot.stateful.device.isInputLeaseValid
import com.zoffl.android.bot.stateful.projects.SessionLocation
import com.zoffl.android.bot.stateful.readiness.Readiness
import com.zoffl.android.bot.util.Result
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import java.time.Duration
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
class StatefulLeaseAndInputCoverageTest {
    @Test
    fun conversationDeviceLeaseDisplayPolicyAndIdleAndClosedTransitions() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val deviceState = MutableStateFlow<DeviceState>(Readiness.Ready(DeviceControlState()))
        val deviceControl = mockk<AndroidDeviceControl> {
            every { state } returns deviceState
            every { register(any(), any()) } returns "owner-idle"
            every { resume(any(), any()) } just Runs
            coEvery { finish(any()) } just Runs
            coEvery { unregister(any()) } just Runs
        }
        val lease = ConversationDeviceLease(
            deviceControl = deviceControl,
            location = SessionLocation("s-1", "/workspace", ConversationOrigin.Bot),
            dispatchers = mockDispatchers(dispatcher),
        )

        assertTrue(lease.state.value is ConversationDeviceLeaseState.Idle)
        assertEquals(DisplayPolicy.VirtualOnly, lease.state.value.displayPolicy)
        assertFalse(leaseRequiresAccess(lease.state.value))
        assertEquals("Device control is closing.", lease.resume().assertFailure())
        assertEquals(Unit, lease.finish().assertSuccess())
        coVerify(exactly = 0) { deviceControl.finish(any()) }

        assertEquals("session failed", lease.close(Result.Failure("session failed")).assertFailure())
        assertTrue(lease.state.value is ConversationDeviceLeaseState.Closed)
        assertEquals(DisplayPolicy.VirtualOnly, lease.state.value.displayPolicy)
        assertFalse(leaseRequiresAccess(lease.state.value))
        assertEquals("session failed", lease.close(Result.Success(Unit)).assertFailure())
        assertEquals("Device control is closed.", lease.start().assertFailure())
        assertEquals("Device control is closing.", lease.resume().assertFailure())
        assertEquals(Unit, lease.finish().assertSuccess())
    }

    @Test
    fun conversationDeviceLeaseDuplicateStartAndReentryUnregistersExtraOwner() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val deviceState = MutableStateFlow<DeviceState>(Readiness.Ready(DeviceControlState()))
        lateinit var lease: ConversationDeviceLease
        var registerCalls = 0
        val deviceControl = mockk<AndroidDeviceControl> {
            every { state } returns deviceState
            every { register(any(), any()) } answers {
                registerCalls += 1
                if (registerCalls == 1) {
                    assertEquals("owner-inner", lease.start().assertSuccess())
                    "owner-outer"
                } else {
                    "owner-inner"
                }
            }
            every { resume(any(), any()) } just Runs
            coEvery { finish(any()) } just Runs
            coEvery { unregister("owner-outer") } throws IllegalStateException("duplicate unregister failed")
            coEvery { unregister("owner-inner") } just Runs
        }
        lease = ConversationDeviceLease(
            deviceControl = deviceControl,
            location = SessionLocation("s-2", "/workspace", ConversationOrigin.OpenChat),
            dispatchers = mockDispatchers(dispatcher),
        )

        assertEquals("owner-inner", lease.start().assertSuccess())
        runCurrent()
        coVerify(exactly = 1) { deviceControl.unregister("owner-outer") }
        assertEquals(DisplayPolicy.PhysicalAllowed, lease.state.value.displayPolicy)
        assertEquals("owner-inner", lease.start().assertSuccess())
        assertEquals(Unit, lease.resume().assertSuccess())
        assertEquals(Unit, lease.resume().assertSuccess())
        assertEquals("owner-inner", lease.start().assertSuccess())
        verify(exactly = 2) { deviceControl.resume("owner-inner", any()) }
        assertEquals(Unit, lease.close(Result.Success(Unit)).assertSuccess())
    }

    @Test
    fun conversationDeviceLeaseStartDuringCloseFailsAfterUnregistering() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val deviceState = MutableStateFlow<DeviceState>(Readiness.Ready(DeviceControlState()))
        lateinit var lease: ConversationDeviceLease
        val deviceControl = mockk<AndroidDeviceControl> {
            every { state } returns deviceState
            every { register(any(), any()) } answers {
                backgroundScope.launch(dispatcher) { lease.close(Result.Success(Unit)) }
                "owner-late"
            }
            coEvery { unregister(any()) } just Runs
        }
        lease = ConversationDeviceLease(
            deviceControl = deviceControl,
            location = SessionLocation("s-3", "/workspace", ConversationOrigin.OpenChat),
            dispatchers = mockDispatchers(dispatcher),
        )

        assertEquals("Device control is closed.", lease.start().assertFailure())
        assertTrue(lease.state.value is ConversationDeviceLeaseState.Closed)
    }

    @Test
    fun conversationDeviceLeaseFinishAndCloseConcurrencyAndFailureMerging() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val deviceState = MutableStateFlow<DeviceState>(Readiness.Ready(DeviceControlState()))
        var finishGate = CompletableDeferred<Unit>()
        var failFinish = true
        var unregisterGate = CompletableDeferred<Unit>()
        val deviceControl = mockk<AndroidDeviceControl> {
            every { state } returns deviceState
            every { register(any(), any()) } returnsMany listOf("owner-1", "owner-2", "owner-3")
            every { resume(any(), any()) } just Runs
            coEvery { finish(any()) } coAnswers {
                finishGate.await()
                if (failFinish) throw IllegalStateException("finish boom")
            }
            coEvery { unregister("owner-1") } just Runs
            coEvery { unregister("owner-2") } coAnswers { unregisterGate.await() }
            coEvery { unregister("owner-3") } throws IllegalStateException("unregister boom")
        }

        val lease1 = ConversationDeviceLease(
            deviceControl = deviceControl,
            location = SessionLocation("s-4", "/workspace", ConversationOrigin.OpenChat),
            dispatchers = mockDispatchers(dispatcher),
        )
        assertEquals("owner-1", lease1.start().assertSuccess())
        val firstFinish = async(start = CoroutineStart.UNDISPATCHED) { lease1.finish() }
        assertEquals(ConversationLeasePhase.Finishing, (lease1.state.value as ConversationDeviceLeaseState.Bound).phase)
        assertEquals("Device control is closed.", lease1.start().assertFailure())
        assertEquals("Device control is closing.", lease1.resume().assertFailure())
        assertEquals(Unit, lease1.finish().assertSuccess())
        finishGate.complete(Unit)
        assertEquals("Could not release device control.", firstFinish.await().assertFailure())
        assertEquals(ConversationLeasePhase.Registered, (lease1.state.value as ConversationDeviceLeaseState.Bound).phase)
        assertEquals(Unit, lease1.close(Result.Success(Unit)).assertSuccess())

        finishGate = CompletableDeferred()
        failFinish = false
        unregisterGate = CompletableDeferred()
        val lease2 = ConversationDeviceLease(
            deviceControl = deviceControl,
            location = SessionLocation("s-5", "/workspace", ConversationOrigin.OpenChat),
            dispatchers = mockDispatchers(dispatcher),
        )
        assertEquals("owner-2", lease2.start().assertSuccess())
        deviceState.value = Readiness.Partial(DeviceControlSetupState(accessRequiredOwners = setOf("owner-2")))
        runCurrent()
        assertTrue(leaseRequiresAccess(lease2.state.value))

        val finishing2 = async(start = CoroutineStart.UNDISPATCHED) { lease2.finish() }
        val closeFirst = async(start = CoroutineStart.UNDISPATCHED) { lease2.close(Result.Failure("session err")) }
        assertEquals(ConversationLeasePhase.Closing, (lease2.state.value as ConversationDeviceLeaseState.Bound).phase)
        assertFalse(leaseRequiresAccess(lease2.state.value))
        assertEquals("Device control is closed.", lease2.start().assertFailure())
        assertEquals("Device control is closing.", lease2.resume().assertFailure())

        deviceState.value = Readiness.Partial(DeviceControlSetupState(active = true, accessRequiredOwners = setOf("owner-2")))
        runCurrent()
        assertFalse(leaseRequiresAccess(lease2.state.value))

        val closeSecond = async(start = CoroutineStart.UNDISPATCHED) { lease2.close(Result.Success(Unit)) }
        finishGate.complete(Unit)
        runCurrent()
        assertEquals(Unit, finishing2.await().assertSuccess())
        assertEquals(ConversationLeasePhase.Closing, (lease2.state.value as ConversationDeviceLeaseState.Bound).phase)

        unregisterGate.complete(Unit)
        runCurrent()
        assertEquals("session err", closeFirst.await().assertFailure())
        assertEquals("session err", closeSecond.await().assertFailure())
        coVerify(exactly = 1) { deviceControl.unregister("owner-2") }

        finishGate = CompletableDeferred()
        val lease3 = ConversationDeviceLease(
            deviceControl = deviceControl,
            location = SessionLocation("s-6", "/workspace", ConversationOrigin.OpenChat),
            dispatchers = mockDispatchers(dispatcher),
        )
        assertEquals("owner-3", lease3.start().assertSuccess())
        val finishing3 = async(start = CoroutineStart.UNDISPATCHED) { lease3.finish() }
        assertEquals("Could not release device control.", lease3.close(Result.Success(Unit)).assertFailure())
        assertTrue(lease3.state.value is ConversationDeviceLeaseState.Closed)
        finishGate.complete(Unit)
        assertEquals(Unit, finishing3.await().assertSuccess())
        assertTrue(lease3.state.value is ConversationDeviceLeaseState.Closed)
    }

    @Test
    fun adbInputSessionRevokeMismatchRecoveryAndReplyProperties() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val input = AdbInputSession(
            mockAdbConnection(MutableStateFlow(AdbConnectionState.Connected())),
            mockDispatchers(dispatcher),
        )

        assertFalse(AdbInputMethodState().leases.connected)
        assertEquals(1L, AdbInputReply.Session(10L, 1L).generation)
        assertEquals(2L, AdbInputReply.Performed(2L).generation)
        assertEquals(3L, AdbInputReply.Failed("err", 3L).generation)

        val lease = input.beginLease("owner-a")
        input.revokeLease("owner-a", "wrong-token")
        input.revokeLease("missing-owner", "wrong-token")
        assertTrue(isInputLeaseValid(input.state.value.leases, "owner-a", lease.token))
        input.revokeLease("owner-a")
        assertFalse(isInputLeaseValid(input.state.value.leases, "owner-a", lease.token))

        input.clearRecovery(99L)
        assertNull(input.state.value.recovery)
        val live = input.beginLease("live")
        input.requestRecoveryIfIdle("prev/.Ime")
        assertNull(input.state.value.recovery)
        ShadowSystemClock.advanceBy(Duration.ofMillis(live.expiresAt - SystemClock.uptimeMillis() + 1L))
        input.requestRecoveryIfIdle("prev/.Ime")
        val recovery = input.state.value.recovery
        assertNotNull(recovery)
        assertEquals("prev/.Ime", recovery!!.previous)
        input.clearRecovery(recovery.id + 1L)
        assertNotNull(input.state.value.recovery)
        input.clearRecovery(recovery.id)
        assertNull(input.state.value.recovery)

        input.completeOperation(1L, AdbInputReply.Performed(0L))
        assertNull(input.state.value.activeOperation)
    }

    @Test
    fun adbInputSessionCancelsInFlightOperationsAcrossAllOperationTypes() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val transport = MutableStateFlow<AdbConnectionState>(AdbConnectionState.Connected())
        val input = AdbInputSession(mockAdbConnection(transport), mockDispatchers(dispatcher))
        input.setAttached(true)

        val lease1 = input.beginLease("owner-1")
        val lookup = async(start = CoroutineStart.UNDISPATCHED) {
            input.acquireSession("owner-1", lease1.token, "pkg.app", 0, -1L)
        }
        assertTrue(input.state.value.activeOperation is ActiveInputOperation.SessionLookup)
        input.beginLease("other-owner")
        assertFalse(lookup.isCompleted)
        val lookupId = activeOperationId(input.state.value.activeOperation!!)
        input.completeOperation(lookupId + 99L, AdbInputReply.Session(9L, 0L))
        assertFalse(lookup.isCompleted)
        input.revokeLease("owner-1", lease1.token)
        assertEquals("cancelled", (lookup.await() as AdbInputReply.Failed).error)

        val lease2 = input.beginLease("owner-2")
        val typing = async(start = CoroutineStart.UNDISPATCHED) {
            input.typeText("owner-2", lease2.token, "pkg.app", 0, 1L, "hello")
        }
        assertTrue(input.state.value.activeOperation is ActiveInputOperation.TextEntry)
        input.beginLease("owner-2")
        assertEquals("cancelled", (typing.await() as AdbInputReply.Failed).error)

        val lease3 = input.beginLease("owner-3")
        val editorAction = async(start = CoroutineStart.UNDISPATCHED) {
            input.performEditorAction("owner-3", lease3.token, "pkg.app", 0, 1L)
        }
        assertTrue(input.state.value.activeOperation is ActiveInputOperation.EditorAction)
        transport.value = AdbConnectionState.Disconnected()
        assertEquals("cancelled", (editorAction.await() as AdbInputReply.Failed).error)
        assertTrue(input.state.value.leases.leases.isEmpty())
        assertFalse(input.state.value.leases.connected)
    }

    @Test
    fun adbInputSessionDetachInFlightAndImmediateValidationFailure() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val input = AdbInputSession(
            mockAdbConnection(MutableStateFlow(AdbConnectionState.Connected())),
            mockDispatchers(dispatcher),
        )
        input.setAttached(true)
        val generation = input.advanceGeneration()
        val lease = input.beginLease("owner")

        val pendingAction = async(start = CoroutineStart.UNDISPATCHED) {
            input.performEditorAction("owner", lease.token, "pkg.app", 0, 5L)
        }
        assertFalse(pendingAction.isCompleted)
        input.setAttached(false)
        assertEquals(AdbInputReply.Failed("stale_input", generation), pendingAction.await())
        assertEquals(
            "stale_input",
            (input.performEditorAction("owner", lease.token, "pkg.app", 0, 5L) as AdbInputReply.Failed).error,
        )

        input.setAttached(true)
        val completingAction = async(start = CoroutineStart.UNDISPATCHED) {
            input.performEditorAction("owner", lease.token, "pkg.app", 0, 5L)
        }
        val activeId = activeOperationId(input.state.value.activeOperation!!)
        input.completeOperation(activeId, AdbInputReply.Performed(generation))
        assertEquals(AdbInputReply.Performed(generation), completingAction.await())

        val watcher = backgroundScope.launch(dispatcher) {
            input.state.collect { current ->
                if (current.activeOperation != null && current.editorAttached) input.setAttached(false)
            }
        }
        val immediate = input.typeText("owner", lease.token, "pkg.app", 0, 5L, "text")
        watcher.cancel()
        assertEquals(AdbInputReply.Failed("stale_input", generation), immediate)
    }
}
